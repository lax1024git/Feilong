use anyhow::Result;
use enigo::{Button, Coordinate, Direction, Enigo, Key, Keyboard, Mouse, Settings};
use serde::Deserialize;

#[derive(Debug, Deserialize)]
pub struct CtrlMsg {
    pub t: String,
    pub a: Option<String>,
    pub x: Option<f64>,
    pub y: Option<f64>,
    pub b: Option<String>,
    pub dy: Option<i32>,
    pub code: Option<String>,
    pub text: Option<String>,
}

pub struct Injector {
    enigo: Enigo,
    width: i32,
    height: i32,
}

impl Injector {
    pub fn new(width: usize, height: usize) -> Result<Self> {
        let (w, h) = screen_size(width, height);
        Ok(Self {
            enigo: Enigo::new(&Settings::default())?,
            width: w,
            height: h,
        })
    }

    pub fn apply(&mut self, msg: &CtrlMsg) -> Result<()> {
        match msg.t.as_str() {
            "mouse" => self.mouse(msg),
            "touch" => self.touch(msg),
            "key" => self.key(msg),
            _ => Ok(()),
        }
    }

    fn map(&self, x: f64, y: f64) -> (i32, i32) {
        let px = (x.clamp(0.0, 1.0) * (self.width as f64 - 1.0)).round() as i32;
        let py = (y.clamp(0.0, 1.0) * (self.height as f64 - 1.0)).round() as i32;
        (px, py)
    }

    fn mouse(&mut self, msg: &CtrlMsg) -> Result<()> {
        if let (Some(x), Some(y)) = (msg.x, msg.y) {
            let (px, py) = self.map(x, y);
            self.enigo.move_mouse(px, py, Coordinate::Abs)?;
        }
        let a = msg.a.as_deref().unwrap_or("");
        let btn = match msg.b.as_deref() {
            Some("right") => Button::Right,
            Some("middle") => Button::Middle,
            _ => Button::Left,
        };
        match a {
            "down" => self.enigo.button(btn, Direction::Press)?,
            "up" => self.enigo.button(btn, Direction::Release)?,
            "wheel" => {
                let dy = msg.dy.unwrap_or(0);
                self.enigo.scroll(dy / 120, enigo::Axis::Vertical)?;
            }
            _ => {}
        }
        Ok(())
    }

    fn touch(&mut self, msg: &CtrlMsg) -> Result<()> {
        let mut m = CtrlMsg {
            t: "mouse".into(),
            a: match msg.a.as_deref() {
                Some("down") => Some("down".into()),
                Some("up") => Some("up".into()),
                _ => Some("move".into()),
            },
            b: Some("left".into()),
            ..msg.clone_coords()
        };
        m.x = msg.x;
        m.y = msg.y;
        self.mouse(&m)
    }

    fn key(&mut self, msg: &CtrlMsg) -> Result<()> {
        let dir = match msg.a.as_deref() {
            Some("up") => Direction::Release,
            _ => Direction::Press,
        };
        if let Some(text) = &msg.text {
            if dir == Direction::Press {
                self.enigo.text(text)?;
            }
            return Ok(());
        }
        if let Some(code) = &msg.code {
            if let Some(k) = map_key(code) {
                self.enigo.key(k, dir)?;
            }
        }
        Ok(())
    }
}

impl CtrlMsg {
    fn clone_coords(&self) -> Self {
        Self {
            t: self.t.clone(),
            a: self.a.clone(),
            x: self.x,
            y: self.y,
            b: self.b.clone(),
            dy: self.dy,
            code: self.code.clone(),
            text: self.text.clone(),
        }
    }
}

fn map_key(code: &str) -> Option<Key> {
    Some(match code {
        "Enter" => Key::Return,
        "Backspace" => Key::Backspace,
        "Tab" => Key::Tab,
        "Escape" => Key::Escape,
        "ArrowUp" => Key::UpArrow,
        "ArrowDown" => Key::DownArrow,
        "ArrowLeft" => Key::LeftArrow,
        "ArrowRight" => Key::RightArrow,
        "Control" => Key::Control,
        "Shift" => Key::Shift,
        "Alt" => Key::Alt,
        "Meta" => Key::Meta,
        "Space" => Key::Space,
        "Delete" => Key::Delete,
        _ if code.starts_with("Key") && code.len() == 4 => {
            Key::Unicode(code.chars().last()?.to_ascii_lowercase())
        }
        _ if code.starts_with("Digit") && code.len() == 6 => {
            Key::Unicode(code.chars().last()?)
        }
        _ => return None,
    })
}

pub fn release_buttons() {
    if let Ok(mut e) = Enigo::new(&Settings::default()) {
        let _ = e.button(Button::Left, Direction::Release);
        let _ = e.button(Button::Right, Direction::Release);
        let _ = e.button(Button::Middle, Direction::Release);
        let _ = e.key(Key::Control, Direction::Release);
        let _ = e.key(Key::Shift, Direction::Release);
        let _ = e.key(Key::Alt, Direction::Release);
        let _ = e.key(Key::Meta, Direction::Release);
    }
    #[cfg(windows)]
    unsafe {
        use windows::Win32::UI::Input::KeyboardAndMouse::{
            SendInput, INPUT, INPUT_0, INPUT_MOUSE, MOUSEEVENTF_LEFTUP, MOUSEEVENTF_MIDDLEUP,
            MOUSEEVENTF_RIGHTUP, MOUSEINPUT,
        };
        for flags in [MOUSEEVENTF_LEFTUP, MOUSEEVENTF_RIGHTUP, MOUSEEVENTF_MIDDLEUP] {
            let mut input = INPUT {
                r#type: INPUT_MOUSE,
                Anonymous: INPUT_0 {
                    mi: MOUSEINPUT {
                        dx: 0,
                        dy: 0,
                        mouseData: 0,
                        dwFlags: flags,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            };
            let _ = SendInput(std::slice::from_mut(&mut input), std::mem::size_of::<INPUT>() as i32);
        }
    }
}

fn screen_size(fw: usize, fh: usize) -> (i32, i32) {
    #[cfg(windows)]
    {
        use windows::Win32::UI::WindowsAndMessaging::{GetSystemMetrics, SM_CXSCREEN, SM_CYSCREEN};
        unsafe {
            let w = GetSystemMetrics(SM_CXSCREEN);
            let h = GetSystemMetrics(SM_CYSCREEN);
            if w > 0 && h > 0 {
                return (w, h);
            }
        }
    }
    (fw as i32, fh as i32)
}
