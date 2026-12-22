# Feilong 远程桌面

Windows 与 Android 互控的远程协助客户端：会话码确认、状态条可断开、WebRTC DataChannel 传屏与键鼠。不做隐蔽远控。

## 仓库

| 目录 | 说明 |
|------|------|
| [protocol/](protocol/) | 信令与 DataChannel 协议 |
| [server/](server/) | Go 信令（账号、设备、会话、TURN 凭证） |
| [client-windows/](client-windows/) | Tauri 2 + DXGI 抓屏 + 键鼠注入 |
| [client-android/](client-android/) | Kotlin Compose Viewer / Host |
| [deploy/coturn/](deploy/coturn/) | coturn 配置 |

## 本地信令（无 Docker）

需要 Go 1.22+。国内若拉模块超时可先设 `GOPROXY=https://goproxy.cn,direct`。

```bash
cd server
go run .
```

默认 `sqlite:feilong.db`，监听 `:8080`。生产请设置：

```
DATABASE_URL=postgres://feilong:feilong@localhost:5432/feilong?sslmode=disable
REDIS_URL=redis://localhost:6379
JWT_SECRET=...
TURN_SECRET=与 coturn static-auth-secret 相同
TURN_URIS=stun:stun.l.google.com:19302,turn:YOUR_HOST:3478
```

Docker：`docker compose up --build`（Postgres + Redis + coturn + 信令）。

## Windows 客户端

需要 Rust、[Tauri 2 前置](https://v2.tauri.app/start/prerequisites/)（Windows 上含 WebView2）。

```bash
cd client-windows/src-tauri
cargo tauri dev
```

若未安装 `cargo-tauri`：`cargo install tauri-cli --version "^2"`。

流程：注册/登录 → 注册设备并连接信令 → 被控端点「获取会话码」→ 控制端输入 6 位码 → 被控端点允许。

## Android 客户端

用 Android Studio 打开 `client-android/`。模拟器访问本机信令用 `http://10.0.2.2:8080`。

作为被控端需要：

1. 系统投屏授权（MediaProjection）
2. 可选：设置里打开 Feilong 无障碍，用于注入点击（会话外不操作）

## TURN 时效凭证

信令 `GET /api/v1/turn` 按 coturn `use-auth-secret` 签发 `timestamp:user` HMAC-SHA1 密码，TTL 1 小时。`TURN_SECRET` 必须与 [deploy/coturn/turnserver.conf](deploy/coturn/turnserver.conf) 里 `static-auth-secret` 一致。
