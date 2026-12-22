mod capture;
mod input_inject;
mod rtc;

use anyhow::Context;
use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use futures_util::{SinkExt, StreamExt};
use rtc::{IceEvent, PeerSession, TurnInfo};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::sync::Arc;
use tauri::{AppHandle, Emitter, Manager, State};
use tokio::sync::{mpsc, Mutex};
use tokio_tungstenite::{connect_async, tungstenite::Message};

struct AppState {
    http: reqwest::Client,
    inner: Mutex<Inner>,
}

struct Inner {
    server: String,
    token: String,
    device_id: String,
    session_id: String,
    ws_tx: Option<mpsc::UnboundedSender<Value>>,
    peer: Option<Arc<PeerSession>>,
    /// peer 尚未创建时缓存远端 ICE，避免 APK 先发 candidate 被丢光 → 黑屏
    pending_remote_ice: Vec<(String, String, u16)>,
}

impl Default for Inner {
    fn default() -> Self {
        Self {
            server: "http://127.0.0.1:8080".into(),
            token: String::new(),
            device_id: String::new(),
            session_id: String::new(),
            ws_tx: None,
            peer: None,
            pending_remote_ice: Vec::new(),
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
struct Creds {
    email: String,
    password: String,
    server: String,
}

#[tauri::command]
async fn register_account(state: State<'_, AppState>, creds: Creds) -> Result<Value, String> {
    auth(&state, "/api/v1/auth/register", creds).await
}

#[tauri::command]
async fn login(state: State<'_, AppState>, creds: Creds) -> Result<Value, String> {
    auth(&state, "/api/v1/auth/login", creds).await
}

async fn read_json(res: reqwest::Response) -> Result<Value, String> {
    let status = res.status();
    let text = res.text().await.map_err(|e| e.to_string())?;
    match serde_json::from_str::<Value>(&text) {
        Ok(v) => Ok(v),
        Err(_) => {
            let snip = text.chars().take(120).collect::<String>().replace('\n', " ");
            if text.to_lowercase().contains("privoxy") || text.to_lowercase().contains("<html") {
                Err(format!(
                    "请求被系统代理拦截（HTTP {status}）。请关闭代理，或用已修复的 Feilong.exe"
                ))
            } else {
                Err(format!("服务器返回非 JSON（HTTP {status}）: {snip}"))
            }
        }
    }
}

async fn auth(state: &AppState, path: &str, creds: Creds) -> Result<Value, String> {
    let url = format!("{}{path}", creds.server.trim_end_matches('/'));
    let res = state
        .http
        .post(&url)
        .json(&json!({"email": creds.email, "password": creds.password}))
        .send()
        .await
        .map_err(|e| e.to_string())?;
    let v = read_json(res).await?;
    if let Some(err) = v.get("error").and_then(|e| e.as_str()) {
        if v.get("token").is_none() {
            return Err(err.into());
        }
    }
    if let Some(tok) = v.get("token").and_then(|t| t.as_str()) {
        let mut g = state.inner.lock().await;
        g.server = creds.server.trim_end_matches('/').to_string();
        g.token = tok.to_string();
    }
    Ok(v)
}

#[tauri::command]
async fn register_device(state: State<'_, AppState>, name: String) -> Result<Value, String> {
    let (server, token) = {
        let g = state.inner.lock().await;
        (g.server.clone(), g.token.clone())
    };
    let res = state
        .http
        .post(format!("{server}/api/v1/devices"))
        .bearer_auth(&token)
        .json(&json!({"name": name, "platform": "windows"}))
        .send()
        .await
        .map_err(|e| e.to_string())?;
    let v = read_json(res).await?;
    if let Some(id) = v.get("ID").or_else(|| v.get("id")).and_then(|x| x.as_str()) {
        state.inner.lock().await.device_id = id.to_string();
    }
    Ok(v)
}

#[tauri::command]
async fn connect_signaling(app: AppHandle, state: State<'_, AppState>) -> Result<(), String> {
    let (server, token, device_id) = {
        let g = state.inner.lock().await;
        (g.server.clone(), g.token.clone(), g.device_id.clone())
    };
    if token.is_empty() || device_id.is_empty() {
        return Err("login and register device first".into());
    }
    let ws_http = server.replace("http://", "ws://").replace("https://", "wss://");
    let url = format!("{ws_http}/api/v1/ws?token={token}");
    let (ws, _) = connect_async(&url).await.map_err(|e| e.to_string())?;
    let (mut sink, mut stream) = ws.split();
    let (tx, mut rx) = mpsc::unbounded_channel::<Value>();
    {
        let mut g = state.inner.lock().await;
        g.ws_tx = Some(tx.clone());
    }
    tokio::spawn(async move {
        while let Some(v) = rx.recv().await {
            let _ = sink.send(Message::Text(v.to_string())).await;
        }
    });
    let _ = tx.send(json!({"type":"hello","payload":{"deviceId": device_id}}));
    let app2 = app.clone();
    let http = state.http.clone();
    tokio::spawn(async move {
        let st = app2.state::<AppState>();
        while let Some(Ok(Message::Text(txt))) = stream.next().await {
            if let Ok(v) = serde_json::from_str::<Value>(&txt) {
                let _ = app2.emit("signal", v.clone());
                if let Err(e) = handle_signal(&app2, &st, &http, v).await {
                    let _ = app2.emit("error", e.to_string());
                }
            }
        }
    });
    let hb = tx.clone();
    tokio::spawn(async move {
        loop {
            tokio::time::sleep(std::time::Duration::from_secs(15)).await;
            if hb.send(json!({"type":"heartbeat","payload":{}})).is_err() {
                break;
            }
        }
    });
    Ok(())
}

async fn handle_signal(app: &AppHandle, st: &AppState, http: &reqwest::Client, v: Value) -> anyhow::Result<()> {
    let typ = v.get("type").and_then(|t| t.as_str()).unwrap_or("");
    let payload = v.get("payload").cloned().unwrap_or(json!({}));
    match typ {
        "session.accepted" => {
            maybe_create_offer(app, st, http, payload).await?;
        }
        "webrtc.sdp" => apply_sdp(app, st, http, payload).await?,
        "webrtc.ice" => {
            let cand = payload.get("candidate").and_then(|x| x.as_str()).unwrap_or("").to_string();
            let mid = payload.get("sdpMid").and_then(|x| x.as_str()).unwrap_or("").to_string();
            let idx = payload.get("sdpMLineIndex").and_then(|x| x.as_u64()).unwrap_or(0) as u16;
            if cand.is_empty() {
                return Ok(());
            }
            let peer = st.inner.lock().await.peer.clone();
            if let Some(p) = peer {
                p.add_ice(cand, mid, idx).await?;
            } else {
                let mut g = st.inner.lock().await;
                if g.pending_remote_ice.len() < 64 {
                    g.pending_remote_ice.push((cand, mid, idx));
                }
            }
        }
        "session.code" => {
            if let Some(sid) = payload.get("sessionId").and_then(|x| x.as_str()) {
                st.inner.lock().await.session_id = sid.to_string();
            }
            if let Some(rf) = app.try_state::<RoleFlag>() {
                *rf.0.lock().unwrap() = Role::Host;
            }
        }
        "session.incoming" => {
            let sid = payload.get("sessionId").and_then(|x| x.as_str()).unwrap_or("").to_string();
            st.inner.lock().await.session_id = sid;
            if let Some(rf) = app.try_state::<RoleFlag>() {
                *rf.0.lock().unwrap() = Role::Host;
            }
        }
        "session.hangup" | "session.rejected" => {
            input_inject::release_buttons();
            let peer = {
                let mut g = st.inner.lock().await;
                g.pending_remote_ice.clear();
                g.peer.take()
            };
            if let Some(p) = peer {
                let _ = tokio::time::timeout(std::time::Duration::from_secs(2), p.close()).await;
            }
            let _ = app.emit("session-ended", ());
        }
        _ => {}
    }
    Ok(())
}

async fn fetch_turn(http: &reqwest::Client, server: &str, token: &str) -> Result<TurnInfo, anyhow::Error> {
    let res = http
        .get(format!("{server}/api/v1/turn"))
        .bearer_auth(token)
        .send()
        .await?;
    let text = res.text().await?;
    let v: Value = serde_json::from_str(&text).unwrap_or_else(|_| json!({}));
    Ok(TurnInfo {
        urls: v
            .get("urls")
            .and_then(|u| u.as_array())
            .map(|a| {
                a.iter()
                    .filter_map(|x| x.as_str().map(|s| s.to_string()))
                    .filter(|s| !s.contains("127.0.0.1") && !s.contains("localhost"))
                    .collect()
            })
            .filter(|u: &Vec<String>| !u.is_empty())
            .unwrap_or_else(|| vec!["stun:stun.l.google.com:19302".into()]),
        username: v.get("username").and_then(|x| x.as_str()).unwrap_or("").into(),
        credential: v.get("credential").and_then(|x| x.as_str()).unwrap_or("").into(),
    })
}

async fn maybe_create_offer(app: &AppHandle, st: &AppState, http: &reqwest::Client, payload: Value) -> anyhow::Result<()> {
    let session_id = payload.get("sessionId").and_then(|x| x.as_str()).unwrap_or("").to_string();
    let (server, token, ws_tx, already) = {
        let mut g = st.inner.lock().await;
        g.session_id = session_id.clone();
        (g.server.clone(), g.token.clone(), g.ws_tx.clone(), g.peer.is_some())
    };
    if already {
        return Ok(());
    }
    let role = app
        .try_state::<RoleFlag>()
        .map(|r| *r.0.lock().unwrap())
        .unwrap_or(Role::Unknown);
    if role != Role::Viewer {
        return Ok(());
    }
    start_viewer_peer(app, st, http, &server, &token, &session_id, ws_tx).await
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Role {
    Unknown,
    Host,
    Viewer,
}

struct RoleFlag(std::sync::Mutex<Role>);

async fn start_viewer_peer(
    app: &AppHandle,
    st: &AppState,
    http: &reqwest::Client,
    server: &str,
    token: &str,
    session_id: &str,
    ws_tx: Option<mpsc::UnboundedSender<Value>>,
) -> anyhow::Result<()> {
    let turn = fetch_turn(http, server, token).await.unwrap_or_else(|_| rtc::TurnInfo::stun_only());
    let (peer, mut ice_rx) = match PeerSession::new(turn).await {
        Ok(v) => v,
        Err(_) => PeerSession::new(rtc::TurnInfo::stun_only()).await?,
    };
    let (frame_tx, mut frame_rx) = mpsc::unbounded_channel();
    peer.listen_channels(false, Some(frame_tx.clone()));
    peer.open_negotiated(false, Some(frame_tx)).await?;
    let offer = peer.create_offer().await?;
    let pending = {
        let mut g = st.inner.lock().await;
        g.peer = Some(peer.clone());
        std::mem::take(&mut g.pending_remote_ice)
    };
    for (c, mid, idx) in pending {
        let _ = peer.add_ice(c, mid, idx).await;
    }
    if let Some(tx) = &ws_tx {
        let _ = tx.send(json!({
            "type":"webrtc.sdp",
            "payload":{"sessionId": session_id, "sdp": offer.sdp, "sdpType": "offer"}
        }));
    }
    let ws2 = ws_tx.clone();
    let sid = session_id.to_string();
    tokio::spawn(async move {
        while let Ok(IceEvent::LocalCandidate {
            candidate,
            sdp_mid,
            sdp_mline_index,
        }) = ice_rx.recv().await
        {
            if let Some(tx) = &ws2 {
                let _ = tx.send(json!({
                    "type":"webrtc.ice",
                    "payload":{
                        "sessionId": sid,
                        "candidate": candidate,
                        "sdpMid": sdp_mid,
                        "sdpMLineIndex": sdp_mline_index
                    }
                }));
            }
        }
    });
    let app2 = app.clone();
    tokio::spawn(async move {
        while let Some(jpeg) = frame_rx.recv().await {
            let b64 = STANDARD.encode(&jpeg);
            let _ = app2.emit("frame", b64);
        }
    });
    Ok(())
}

async fn apply_sdp(app: &AppHandle, st: &AppState, http: &reqwest::Client, payload: Value) -> anyhow::Result<()> {
    let sdp = payload.get("sdp").and_then(|x| x.as_str()).unwrap_or("").to_string();
    let sdp_type = payload.get("sdpType").and_then(|x| x.as_str()).unwrap_or("").to_string();
    let session_id = payload.get("sessionId").and_then(|x| x.as_str()).unwrap_or("").to_string();
    if sdp_type == "offer" {
        let (server, token, ws_tx) = {
            let g = st.inner.lock().await;
            (g.server.clone(), g.token.clone(), g.ws_tx.clone())
        };
        let turn = fetch_turn(http, &server, &token).await.unwrap_or_else(|_| rtc::TurnInfo::stun_only());
        let (peer, mut ice_rx) = match PeerSession::new(turn).await {
            Ok(v) => v,
            Err(_) => PeerSession::new(rtc::TurnInfo::stun_only()).await?,
        };
        peer.listen_channels(true, None);
        peer.open_negotiated(true, None).await?;
        let answer = peer.handle_offer(sdp).await?;
        let p2 = peer.clone();
        tokio::spawn(async move { p2.run_host_capture().await });
        let pending = {
            let mut g = st.inner.lock().await;
            g.peer = Some(peer.clone());
            std::mem::take(&mut g.pending_remote_ice)
        };
        for (c, mid, idx) in pending {
            let _ = peer.add_ice(c, mid, idx).await;
        }
        if let Some(tx) = &ws_tx {
            let _ = tx.send(json!({
                "type":"webrtc.sdp",
                "payload":{"sessionId": session_id, "sdp": answer.sdp, "sdpType": "answer"}
            }));
        }
        let ws2 = ws_tx;
        tokio::spawn(async move {
            while let Ok(IceEvent::LocalCandidate {
                candidate,
                sdp_mid,
                sdp_mline_index,
            }) = ice_rx.recv().await
            {
                if let Some(tx) = &ws2 {
                    let _ = tx.send(json!({
                        "type":"webrtc.ice",
                        "payload":{
                            "sessionId": session_id,
                            "candidate": candidate,
                            "sdpMid": sdp_mid,
                            "sdpMLineIndex": sdp_mline_index
                        }
                    }));
                }
            }
        });
        let _ = app;
        Ok(())
    } else {
        let g = st.inner.lock().await;
        if let Some(p) = &g.peer {
            p.handle_answer(sdp).await?;
        }
        Ok(())
    }
}

async fn ensure_ready(app: &AppHandle, state: &State<'_, AppState>, creds: Creds, name: String) -> Result<(), String> {
    let server = creds.server.trim_end_matches('/').to_string();
    let need_login = {
        let g = state.inner.lock().await;
        g.token.is_empty() || g.server != server
    };
    if need_login {
        let v = auth(state, "/api/v1/auth/login", creds.clone()).await?;
        let tok = v.get("token").and_then(|t| t.as_str()).unwrap_or("");
        if tok.is_empty() {
            let _ = auth(state, "/api/v1/auth/register", creds.clone()).await;
            let v2 = auth(state, "/api/v1/auth/login", creds).await?;
            if v2.get("token").and_then(|t| t.as_str()).unwrap_or("").is_empty() {
                return Err(v2
                    .get("error")
                    .and_then(|e| e.as_str())
                    .unwrap_or("登录失败")
                    .into());
            }
        }
    } else {
        state.inner.lock().await.server = server;
    }
    let need_device = state.inner.lock().await.device_id.is_empty();
    if need_device {
        register_device(state.clone(), name).await?;
    }
    let need_ws = state.inner.lock().await.ws_tx.is_none();
    if need_ws {
        connect_signaling(app.clone(), state.clone()).await?;
        tokio::time::sleep(std::time::Duration::from_millis(200)).await;
    }
    Ok(())
}

#[tauri::command]
async fn boot_and_code(
    app: AppHandle,
    state: State<'_, AppState>,
    creds: Creds,
    name: String,
) -> Result<Value, String> {
    ensure_ready(&app, &state, creds, name).await?;
    request_code(app, state).await
}

#[tauri::command]
async fn boot_and_invite(
    app: AppHandle,
    state: State<'_, AppState>,
    creds: Creds,
    name: String,
    code: String,
) -> Result<(), String> {
    ensure_ready(&app, &state, creds, name).await?;
    invite(app, state, code).await
}

#[tauri::command]
async fn request_code(app: AppHandle, state: State<'_, AppState>) -> Result<Value, String> {
    *app.state::<RoleFlag>().0.lock().unwrap() = Role::Host;
    let (server, token, device_id) = {
        let g = state.inner.lock().await;
        (g.server.clone(), g.token.clone(), g.device_id.clone())
    };
    if token.is_empty() {
        return Err("请先登录".into());
    }
    if device_id.is_empty() {
        return Err("请先点击「注册设备并连接信令」".into());
    }
    let res = state
        .http
        .post(format!("{server}/api/v1/session/code"))
        .bearer_auth(&token)
        .json(&json!({"deviceId": device_id}))
        .send()
        .await
        .map_err(|e| e.to_string())?;
    let v = read_json(res).await?;
    if v.get("code").and_then(|c| c.as_str()).is_none() {
        return Err(v.get("error").and_then(|e| e.as_str()).unwrap_or("获取会话码失败").into());
    }
    if let Some(sid) = v.get("sessionId").and_then(|x| x.as_str()) {
        state.inner.lock().await.session_id = sid.to_string();
    }
    // 只走 HTTP 建码；服务端会顺带 WS 推送，勿再发 session.code 以免双码
    Ok(v)
}

#[tauri::command]
async fn invite(app: AppHandle, state: State<'_, AppState>, code: String) -> Result<(), String> {
    *app.state::<RoleFlag>().0.lock().unwrap() = Role::Viewer;
    send_ws(&state, json!({"type":"session.invite","payload":{"code": code}})).await
}

#[tauri::command]
async fn accept_session(app: AppHandle, state: State<'_, AppState>) -> Result<(), String> {
    *app.state::<RoleFlag>().0.lock().unwrap() = Role::Host;
    let sid = state.inner.lock().await.session_id.clone();
    send_ws(&state, json!({"type":"session.accept","payload":{"sessionId": sid}})).await
}

#[tauri::command]
async fn reject_session(state: State<'_, AppState>) -> Result<(), String> {
    let sid = state.inner.lock().await.session_id.clone();
    send_ws(&state, json!({"type":"session.reject","payload":{"sessionId": sid, "reason":"declined"}})).await
}

#[tauri::command]
async fn hangup(app: AppHandle, state: State<'_, AppState>) -> Result<(), String> {
    input_inject::release_buttons();
    let was_host = *app.state::<RoleFlag>().0.lock().unwrap() == Role::Host;
    let (sid, peer) = {
        let mut g = state.inner.lock().await;
        g.pending_remote_ice.clear();
        (g.session_id.clone(), g.peer.take())
    };
    if let Some(p) = peer {
        let _ = tokio::time::timeout(std::time::Duration::from_secs(2), p.close()).await;
    }
    // 被控端挂断后仍保持 Host，等服务端推送新会话码
    *app.state::<RoleFlag>().0.lock().unwrap() = if was_host {
        Role::Host
    } else {
        Role::Unknown
    };
    let _ = app.emit("session-ended", ());
    send_ws(&state, json!({"type":"session.hangup","payload":{"sessionId": sid}})).await
}

#[tauri::command]
async fn send_ctrl(state: State<'_, AppState>, msg: Value) -> Result<(), String> {
    let g = state.inner.lock().await;
    if let Some(p) = &g.peer {
        p.send_ctrl(msg).await.map_err(|e| e.to_string())?;
    }
    Ok(())
}

async fn send_ws(state: &AppState, v: Value) -> Result<(), String> {
    let g = state.inner.lock().await;
    g.ws_tx
        .as_ref()
        .context("not connected")
        .map_err(|e| e.to_string())?
        .send(v)
        .map_err(|e| e.to_string())
}

pub fn run() {
    tauri::Builder::default()
        .manage(AppState {
            http: reqwest::Client::builder()
                .no_proxy()
                .build()
                .unwrap_or_else(|_| reqwest::Client::new()),
            inner: Mutex::new(Inner::default()),
        })
        .manage(RoleFlag(std::sync::Mutex::new(Role::Unknown)))
        .invoke_handler(tauri::generate_handler![
            register_account,
            login,
            register_device,
            connect_signaling,
            boot_and_code,
            boot_and_invite,
            request_code,
            invite,
            accept_session,
            reject_session,
            hangup,
            send_ctrl
        ])
        .run(tauri::generate_context!())
        .expect("error while running Feilong");
}
