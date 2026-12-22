use crate::capture::{pack_frame, quality_params, set_quality, unpack_frame, DxgiCapture};
use crate::input_inject::{CtrlMsg, Injector};
use anyhow::Result;
use bytes::Bytes;
use parking_lot::Mutex as StdMutex;
use serde_json::json;
use std::sync::Arc;
use tokio::sync::{broadcast, mpsc, Mutex};
use webrtc::api::interceptor_registry::register_default_interceptors;
use webrtc::api::media_engine::MediaEngine;
use webrtc::api::APIBuilder;
use webrtc::data_channel::data_channel_init::RTCDataChannelInit;
use webrtc::data_channel::data_channel_message::DataChannelMessage;
use webrtc::data_channel::data_channel_state::RTCDataChannelState;
use webrtc::data_channel::RTCDataChannel;
use webrtc::ice_transport::ice_candidate::RTCIceCandidateInit;
use webrtc::ice_transport::ice_server::RTCIceServer;
use webrtc::interceptor::registry::Registry;
use webrtc::peer_connection::configuration::RTCConfiguration;
use webrtc::peer_connection::sdp::session_description::RTCSessionDescription;
use webrtc::peer_connection::RTCPeerConnection;

pub struct TurnInfo {
    pub urls: Vec<String>,
    pub username: String,
    pub credential: String,
}

impl TurnInfo {
    pub fn stun_only() -> Self {
        Self {
            urls: vec!["stun:stun.l.google.com:19302".into()],
            username: String::new(),
            credential: String::new(),
        }
    }

    pub fn ice_servers(&self) -> Vec<RTCIceServer> {
        let mut stun = Vec::new();
        let mut turn = Vec::new();
        for u in &self.urls {
            if u.starts_with("turn:") || u.starts_with("turns:") {
                turn.push(u.clone());
            } else if u.starts_with("stun:") {
                stun.push(u.clone());
            }
        }
        if stun.is_empty() {
            stun.push("stun:stun.l.google.com:19302".into());
        }
        let mut out = vec![RTCIceServer {
            urls: stun,
            ..Default::default()
        }];
        if !turn.is_empty() && !self.username.is_empty() {
            out.push(RTCIceServer {
                urls: turn,
                username: self.username.clone(),
                credential: self.credential.clone(),
                ..Default::default()
            });
        }
        out
    }
}

#[derive(Clone)]
pub enum IceEvent {
    LocalCandidate {
        candidate: String,
        sdp_mid: String,
        sdp_mline_index: u16,
    },
}

pub struct PeerSession {
    pc: Arc<RTCPeerConnection>,
    ctrl: Mutex<Option<Arc<RTCDataChannel>>>,
    screen: Mutex<Option<Arc<RTCDataChannel>>>,
    pending_ice: Mutex<Vec<(String, String, u16)>>,
    remote_ready: Mutex<bool>,
}

impl PeerSession {
    pub async fn new(turn: TurnInfo) -> Result<(Arc<Self>, broadcast::Receiver<IceEvent>)> {
        let mut m = MediaEngine::default();
        m.register_default_codecs()?;
        let mut registry = Registry::new();
        registry = register_default_interceptors(registry, &mut m)?;
        let api = APIBuilder::new()
            .with_media_engine(m)
            .with_interceptor_registry(registry)
            .build();
        let config = RTCConfiguration {
            ice_servers: turn.ice_servers(),
            ..Default::default()
        };
        let pc = Arc::new(api.new_peer_connection(config).await?);
        let (ice_tx, ice_rx) = broadcast::channel(64);
        let sess = Arc::new(Self {
            pc: pc.clone(),
            ctrl: Mutex::new(None),
            screen: Mutex::new(None),
            pending_ice: Mutex::new(Vec::new()),
            remote_ready: Mutex::new(false),
        });
        pc.on_ice_candidate(Box::new(move |c| {
            let ice_tx = ice_tx.clone();
            Box::pin(async move {
                if let Some(c) = c {
                    if let Ok(init) = c.to_json() {
                        let _ = ice_tx.send(IceEvent::LocalCandidate {
                            candidate: init.candidate,
                            sdp_mid: init.sdp_mid.unwrap_or_default(),
                            sdp_mline_index: init.sdp_mline_index.unwrap_or(0),
                        });
                    }
                }
            })
        }));
        Ok((sess, ice_rx))
    }

    pub async fn add_ice(&self, candidate: String, sdp_mid: String, sdp_mline_index: u16) -> Result<()> {
        if !*self.remote_ready.lock().await {
            self.pending_ice.lock().await.push((candidate, sdp_mid, sdp_mline_index));
            return Ok(());
        }
        self.add_ice_now(candidate, sdp_mid, sdp_mline_index).await
    }

    async fn add_ice_now(&self, candidate: String, sdp_mid: String, sdp_mline_index: u16) -> Result<()> {
        let init = RTCIceCandidateInit {
            candidate,
            sdp_mid: Some(sdp_mid),
            sdp_mline_index: Some(sdp_mline_index),
            username_fragment: None,
        };
        self.pc.add_ice_candidate(init).await?;
        Ok(())
    }

    async fn flush_ice(&self) -> Result<()> {
        *self.remote_ready.lock().await = true;
        let pending = std::mem::take(&mut *self.pending_ice.lock().await);
        for (c, mid, idx) in pending {
            self.add_ice_now(c, mid, idx).await?;
        }
        Ok(())
    }

    pub async fn open_negotiated(
        self: &Arc<Self>,
        as_host: bool,
        frame_tx: Option<mpsc::UnboundedSender<Vec<u8>>>,
    ) -> Result<()> {
        if self.ctrl.lock().await.is_some() {
            return Ok(());
        }
        let ctrl_init = RTCDataChannelInit {
            negotiated: Some(0),
            ordered: Some(true),
            ..Default::default()
        };
        let screen_init = RTCDataChannelInit {
            negotiated: Some(1),
            ordered: Some(true),
            ..Default::default()
        };
        let ctrl = self.pc.create_data_channel("feilong-ctrl", Some(ctrl_init)).await?;
        let screen = self.pc.create_data_channel("feilong-screen", Some(screen_init)).await?;
        *self.ctrl.lock().await = Some(ctrl.clone());
        *self.screen.lock().await = Some(screen.clone());
        if as_host {
            attach_host_input(ctrl);
        }
        if let Some(tx) = frame_tx {
            attach_viewer_frames(screen, tx);
        }
        Ok(())
    }

    pub async fn create_offer(self: &Arc<Self>) -> Result<RTCSessionDescription> {
        let offer = self.pc.create_offer(None).await?;
        self.pc.set_local_description(offer.clone()).await?;
        Ok(offer)
    }

    pub async fn handle_offer(self: &Arc<Self>, sdp: String) -> Result<RTCSessionDescription> {
        let offer = RTCSessionDescription::offer(sdp)?;
        self.pc.set_remote_description(offer).await?;
        self.flush_ice().await?;
        let answer = self.pc.create_answer(None).await?;
        self.pc.set_local_description(answer.clone()).await?;
        Ok(answer)
    }

    pub async fn handle_answer(&self, sdp: String) -> Result<()> {
        let answer = RTCSessionDescription::answer(sdp)?;
        self.pc.set_remote_description(answer).await?;
        self.flush_ice().await?;
        Ok(())
    }

    pub fn listen_channels(self: &Arc<Self>, as_host: bool, frame_tx: Option<mpsc::UnboundedSender<Vec<u8>>>) {
        let sess = self.clone();
        self.pc.on_data_channel(Box::new(move |dc| {
            let sess = sess.clone();
            let frame_tx = frame_tx.clone();
            Box::pin(async move {
                let label = dc.label().to_string();
                match label.as_str() {
                    "feilong-ctrl" => {
                        *sess.ctrl.lock().await = Some(dc.clone());
                        if as_host {
                            attach_host_input(dc);
                        }
                    }
                    "feilong-screen" => {
                        *sess.screen.lock().await = Some(dc.clone());
                        if let Some(tx) = frame_tx {
                            attach_viewer_frames(dc, tx);
                        }
                    }
                    _ => {}
                }
            })
        }));
        if as_host {
            if let Ok(guard) = self.ctrl.try_lock() {
                if let Some(dc) = guard.clone() {
                    attach_host_input(dc);
                }
            }
        }
    }

    pub async fn bind_local_channels_as_viewer(self: &Arc<Self>, frame_tx: mpsc::UnboundedSender<Vec<u8>>) {
        if let Some(dc) = self.screen.lock().await.clone() {
            attach_viewer_frames(dc, frame_tx);
        }
        if let Some(dc) = self.ctrl.lock().await.clone() {
            let _ = dc.send_text(json!({"t":"hello","role":"viewer"}).to_string()).await;
        }
    }

    pub async fn send_ctrl(&self, v: serde_json::Value) -> Result<()> {
        if let Some(dc) = self.ctrl.lock().await.as_ref() {
            dc.send_text(v.to_string()).await?;
        }
        Ok(())
    }

    pub async fn run_host_capture(self: Arc<Self>) {
        // 等 DataChannel OPEN，否则早期帧全部丢弃 → 对端一直黑屏
        for _ in 0..200 {
            let open = {
                let g = self.screen.lock().await;
                g.as_ref()
                    .map(|dc| dc.ready_state() == RTCDataChannelState::Open)
                    .unwrap_or(false)
            };
            if open {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
        }

        let (tx, mut rx) = mpsc::channel::<Vec<u8>>(4);
        std::thread::spawn(move || {
            let mut cap = match DxgiCapture::primary() {
                Ok(c) => c,
                Err(e) => {
                    eprintln!("DXGI capture failed: {e}");
                    return;
                }
            };
            let _ = tx.blocking_send(
                serde_json::to_vec(&json!({"meta":true,"w":cap.width,"h":cap.height})).unwrap_or_default(),
            );
            let mut id = 0u32;
            loop {
                let (max_w, q, wait_ms) = quality_params();
                match cap.grab_jpeg(q, max_w) {
                    Ok(jpeg) => {
                        id = id.wrapping_add(1);
                        if tx.blocking_send(pack_frame(id, &jpeg)).is_err() {
                            break;
                        }
                    }
                    Err(e) => eprintln!("grab_jpeg: {e}"),
                }
                std::thread::sleep(std::time::Duration::from_millis(wait_ms));
            }
        });
        let mut sent = 0u64;
        let mut fail = 0u64;
        while let Some(pkt) = rx.recv().await {
            if pkt.starts_with(b"{\"meta\"") {
                if let Ok(v) = serde_json::from_slice::<serde_json::Value>(&pkt) {
                    let _ = self
                        .send_ctrl(json!({
                            "t":"hello",
                            "w": v.get("w").and_then(|x| x.as_u64()).unwrap_or(0),
                            "h": v.get("h").and_then(|x| x.as_u64()).unwrap_or(0),
                            "platform":"windows"
                        }))
                        .await;
                }
                continue;
            }
            // 背压：缓冲过大时丢帧，避免塞满 SCTP
            let dc = self.screen.lock().await.as_ref().cloned();
            if let Some(dc) = dc {
                if dc.ready_state() != RTCDataChannelState::Open {
                    fail += 1;
                    continue;
                }
                if dc.buffered_amount().await > 512 * 1024 {
                    continue;
                }
                match dc.send(&Bytes::from(pkt)).await {
                    Ok(_) => {
                        sent += 1;
                        if sent == 1 || sent % 60 == 0 {
                            eprintln!("host frames sent={sent} fail={fail}");
                        }
                    }
                    Err(e) => {
                        fail += 1;
                        if fail <= 5 || fail % 30 == 0 {
                            eprintln!("screen send fail ({fail}): {e}");
                        }
                    }
                }
            }
        }
    }

    pub async fn close(&self) {
        let _ = self.pc.close().await;
    }
}

fn attach_host_input(dc: Arc<RTCDataChannel>) {
    let inj = Arc::new(StdMutex::new(Injector::new(1920, 1080).ok()));
    dc.on_message(Box::new(move |msg: DataChannelMessage| {
        let inj = inj.clone();
        let data = msg.data.to_vec();
        Box::pin(async move {
            let Ok(txt) = std::str::from_utf8(&data) else { return };
            let Ok(ctrl) = serde_json::from_str::<CtrlMsg>(txt) else { return };
            if ctrl.t == "hangup" {
                crate::input_inject::release_buttons();
                return;
            }
            if ctrl.t == "quality" {
                if let Some(a) = ctrl.a.as_deref() {
                    set_quality(a);
                }
                return;
            }
            if let Some(ref mut i) = *inj.lock() {
                let _ = i.apply(&ctrl);
            }
        })
    }));
}

fn attach_viewer_frames(dc: Arc<RTCDataChannel>, tx: mpsc::UnboundedSender<Vec<u8>>) {
    dc.on_message(Box::new(move |msg: DataChannelMessage| {
        let data = msg.data.to_vec();
        let tx = tx.clone();
        Box::pin(async move {
            if let Some((_, jpeg)) = unpack_frame(&data) {
                let _ = tx.send(jpeg.to_vec());
            }
        })
    }));
}
