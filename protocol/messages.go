package protocol

const (
	TypeHello           = "hello"
	TypeHelloOK         = "hello.ok"
	TypeHeartbeat       = "heartbeat"
	TypeSessionCode     = "session.code"
	TypeSessionInvite   = "session.invite"
	TypeSessionIncoming = "session.incoming"
	TypeSessionAccept   = "session.accept"
	TypeSessionAccepted = "session.accepted"
	TypeSessionReject   = "session.reject"
	TypeSessionRejected = "session.rejected"
	TypeSessionHangup   = "session.hangup"
	TypeWebrtcSDP       = "webrtc.sdp"
	TypeWebrtcICE       = "webrtc.ice"
	TypeError           = "error"

	ChannelCtrl   = "feilong-ctrl"
	ChannelScreen = "feilong-screen"
	VideoTrackID  = "feilong-display"

	ScreenMagic = "FLJ1"
)

type Envelope struct {
	Type    string `json:"type"`
	ID      string `json:"id,omitempty"`
	Payload any    `json:"payload,omitempty"`
}

type HelloPayload struct {
	DeviceID string `json:"deviceId"`
}

type SessionInvitePayload struct {
	Code     string `json:"code,omitempty"`
	DeviceID string `json:"deviceId,omitempty"`
}

type SessionIDPayload struct {
	SessionID string `json:"sessionId"`
	Reason    string `json:"reason,omitempty"`
}

type SDPPayload struct {
	SessionID string `json:"sessionId"`
	SDP       string `json:"sdp"`
	SDPType   string `json:"sdpType"`
}

type ICEPayload struct {
	SessionID    string `json:"sessionId"`
	Candidate    string `json:"candidate"`
	SDPMid       string `json:"sdpMid"`
	SDPMLineIndex int   `json:"sdpMLineIndex"`
}
