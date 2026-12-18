//! 输入缝（R12）：窗口事件 → **逻辑画布坐标** → 宿主命中链。
//!
//! ## 边界（本波铁律 11 的落点）
//!
//! 命中判定（`submitButton` / 滚动 / div 命中）归**视图宿主**，Rust 侧一格都不许判：
//! 同一条坐标在 Era 里到底命中哪个按钮/哪一行 div，取决于文字度量、折行与 `ButtonLayer`
//! 的几何，那些全在 JVM 侧（`render` + `render-canvas`）。在这里再实现一份 = 两套命中
//! 结果迟早分叉，且分叉了只有玩家点不中时才发现。
//!
//! 所以本模块只做两件事：
//!
//! 1. **换算**：表面像素 → 逻辑坐标（[`Framing::to_logical`]），滚轮行 → 像素；
//! 2. **翻译**：winit 事件 → [`HostInput`]，键名对齐 Era 的 `Keys` 名表
//!    （`Enter` / `PageUp` / `D0` / `F1` …，见 `HotkeyErbProgram.KEY_NAMES.TABLE`）。
//!
//! 出口是一个 [`InputSink`]：KMP 宿主（`desktop-ffi`，R14）实现它并把事件送进
//! `GameHost.submitButton` / 滚动 / div 命中；本波的 `--input-script` 回放与
//! `--input-trace` 打印是同一口子的验证面 —— 换算对不对，不需要玩家点，跑脚本就能对上。

use winit::event::{ElementState, MouseButton, MouseScrollDelta, WindowEvent};
use winit::keyboard::{Key, NamedKey};

use crate::framing::Framing;

/// 滚轮一行折算多少逻辑像素。
///
/// 与 Android 侧 `MotionEvent.ACTION_SCROLL` 的「一行」口径取同值：Era 的滚动步进
/// 以行为单位，像素到行由宿主按行高换算；这里只负责把「行」还原成像素，
/// 保证桌面滚一格 == Android 滚一格。
pub const WHEEL_LINE_PX: f32 = 40.0;

/// 指针键（与 winit 的 `MouseButton` 一一对应，去掉 winit 依赖以便单测）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PointerButton {
    Left,
    Right,
    Middle,
    Back,
    Forward,
    Other(u16),
}

/// Era `Keys` 名表里的键名（`HotkeyErbProgram` 的 `TABLE`：WinForms 口径）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum KeyName {
    Enter,
    Escape,
    Space,
    Tab,
    Backspace,
    Delete,
    Insert,
    Home,
    End,
    PageUp,
    PageDown,
    Up,
    Down,
    Left,
    Right,
    F(u8),
    /// 字母/数字/其他字符：字母 → `A`..`Z`，主键盘数字 → `D0`..`D9`。
    Char(char),
}

impl KeyName {
    /// Era 键名（`KEYS` 表可查的字符串）。
    pub fn as_str(&self) -> String {
        match self {
            Self::Enter => "Enter".into(),
            Self::Escape => "Escape".into(),
            Self::Space => "Space".into(),
            Self::Tab => "Tab".into(),
            Self::Backspace => "Backspace".into(),
            Self::Delete => "Delete".into(),
            Self::Insert => "Insert".into(),
            Self::Home => "Home".into(),
            Self::End => "End".into(),
            Self::PageUp => "PageUp".into(),
            Self::PageDown => "PageDown".into(),
            Self::Up => "Up".into(),
            Self::Down => "Down".into(),
            Self::Left => "Left".into(),
            Self::Right => "Right".into(),
            Self::F(n) => format!("F{n}"),
            Self::Char(c) if c.is_ascii_alphabetic() => {
                c.to_ascii_uppercase().to_string()
            }
            Self::Char(c) if c.is_ascii_digit() => format!("D{c}"),
            Self::Char(c) => c.to_string(),
        }
    }

    /// 从 Era 键名反解（`--input-script` 用；大小写不敏感）。
    pub fn parse(name: &str) -> Option<Self> {
        let lower = name.trim().to_ascii_lowercase();
        let named = match lower.as_str() {
            "enter" | "return" => Some(Self::Enter),
            "escape" | "esc" => Some(Self::Escape),
            "space" => Some(Self::Space),
            "tab" => Some(Self::Tab),
            "backspace" => Some(Self::Backspace),
            "delete" | "del" => Some(Self::Delete),
            "insert" | "ins" => Some(Self::Insert),
            "home" => Some(Self::Home),
            "end" => Some(Self::End),
            "pageup" | "prior" => Some(Self::PageUp),
            "pagedown" | "next" => Some(Self::PageDown),
            "up" => Some(Self::Up),
            "down" => Some(Self::Down),
            "left" => Some(Self::Left),
            "right" => Some(Self::Right),
            _ => None,
        };
        if named.is_some() {
            return named;
        }
        if let Some(rest) = lower.strip_prefix('f') {
            if let Ok(n) = rest.parse::<u8>() {
                return (1..=24).contains(&n).then_some(Self::F(n));
            }
        }
        if lower.chars().count() == 1 {
            // 只认 ASCII 单字符：Era 的字符键名来自 VK 码（A-Z / 0-9），
            // 放过任意 Unicode 单字会把拼错的键名静默当成字符键。
            return lower
                .chars()
                .next()
                .filter(char::is_ascii_alphanumeric)
                .map(Self::Char);
        }
        if let Some(rest) = lower.strip_prefix('d') {
            if rest.len() == 1 {
                if let Some(c) = rest.chars().next().filter(char::is_ascii_digit) {
                    return Some(Self::Char(c));
                }
            }
        }
        None
    }
}

/// 一条宿主输入（坐标一律是**逻辑画布坐标**，与 `DrawCmd` 同一参照系）。
#[derive(Clone, Debug, PartialEq)]
pub enum HostInput {
    Pointer {
        x: f32,
        y: f32,
    },
    Button {
        x: f32,
        y: f32,
        button: PointerButton,
        pressed: bool,
    },
    /// 滚轮：正 `dy` = 向下滚（内容上移）。单位是逻辑像素。
    Wheel {
        x: f32,
        y: f32,
        dx: f32,
        dy: f32,
    },
    Key {
        key: KeyName,
        pressed: bool,
        repeat: bool,
    },
    Text {
        text: String,
    },
    Focus {
        focused: bool,
    },
}

impl HostInput {
    /// 稳定的一行文本（`--input-trace` 的输出格式；子进程测试按它断言）。
    pub fn line(&self) -> String {
        match self {
            Self::Pointer { x, y } => format!("pointer x={x:.3} y={y:.3}"),
            Self::Button {
                x,
                y,
                button,
                pressed,
            } => format!(
                "button {} x={x:.3} y={y:.3} pressed={pressed}",
                button_name(*button)
            ),
            Self::Wheel { x, y, dx, dy } => {
                format!("wheel x={x:.3} y={y:.3} dx={dx:.3} dy={dy:.3}")
            }
            Self::Key {
                key,
                pressed,
                repeat,
            } => format!(
                "key {} pressed={pressed} repeat={repeat}",
                key.as_str()
            ),
            Self::Text { text } => format!("text {text}"),
            Self::Focus { focused } => format!("focus focused={focused}"),
        }
    }
}

fn button_name(b: PointerButton) -> String {
    match b {
        PointerButton::Left => "left".into(),
        PointerButton::Right => "right".into(),
        PointerButton::Middle => "middle".into(),
        PointerButton::Back => "back".into(),
        PointerButton::Forward => "forward".into(),
        PointerButton::Other(n) => format!("other{n}"),
    }
}

/// 宿主命中链的接入口。
pub trait InputSink {
    fn on_input(&mut self, ev: HostInput);
}

/// 丢弃一切输入（离屏 / 对拍档）。
pub struct NullSink;

impl InputSink for NullSink {
    fn on_input(&mut self, _ev: HostInput) {}
}

/// 收进内存并（可选）逐行打印（`--input-trace`）。**不做命中**，只记录。
pub struct TraceSink {
    pub events: Vec<HostInput>,
    pub echo: bool,
}

impl TraceSink {
    pub fn new(echo: bool) -> Self {
        Self {
            events: Vec::new(),
            echo,
        }
    }
}

impl InputSink for TraceSink {
    fn on_input(&mut self, ev: HostInput) {
        if self.echo {
            println!("input: {}", ev.line());
        }
        self.events.push(ev);
    }
}

/// winit 事件 → [`HostInput`] 的翻译器。持最近一次指针位置（按钮/滚轮事件自带坐标
/// 才在部分平台成立，winit 的 `MouseInput` 就不给坐标）。
///
/// 滚动/按键等**不改变**指针位置；`CursorMoved` 同时更新位置并产出一条 `Pointer`。
pub struct Translator {
    pointer: (f32, f32),
}

impl Default for Translator {
    fn default() -> Self {
        Self::new()
    }
}

impl Translator {
    pub fn new() -> Self {
        Self {
            pointer: (0.0, 0.0),
        }
    }

    /// 当前指针（逻辑坐标）。
    pub fn pointer(&self) -> (f32, f32) {
        self.pointer
    }

    /// 翻译一条窗口事件；与本缝无关的返回 `None`。
    pub fn on_event(&mut self, ev: &WindowEvent, framing: &Framing) -> Option<HostInput> {
        match ev {
            WindowEvent::CursorMoved { position, .. } => {
                let (x, y) = framing.to_logical(position.x as f32, position.y as f32);
                self.pointer = (x, y);
                Some(HostInput::Pointer { x, y })
            }
            WindowEvent::MouseInput { state, button, .. } => {
                let (x, y) = self.pointer;
                Some(HostInput::Button {
                    x,
                    y,
                    button: map_button(*button),
                    pressed: *state == ElementState::Pressed,
                })
            }
            WindowEvent::MouseWheel { delta, .. } => {
                let (x, y) = self.pointer;
                let (dx, dy) = map_wheel(*delta, framing.scale);
                Some(HostInput::Wheel { x, y, dx, dy })
            }
            WindowEvent::KeyboardInput { event, .. } => {
                let key = key_name(&event.logical_key)?;
                Some(HostInput::Key {
                    key,
                    pressed: event.state == ElementState::Pressed,
                    repeat: event.repeat,
                })
            }
            WindowEvent::Focused(focused) => Some(HostInput::Focus { focused: *focused }),
            _ => None,
        }
    }
}

/// winit 滚轮 → 逻辑像素。
///
/// `LineDelta` 按 [`WHEEL_LINE_PX`] 折像素；`PixelDelta` 是**物理**像素（触控板），
/// 除 `scale` 回逻辑。正负号沿用平台约定（向下滚 `dy > 0`）。
pub fn map_wheel(delta: MouseScrollDelta, scale: f32) -> (f32, f32) {
    let s = if scale > 0.0 { scale } else { 1.0 };
    match delta {
        MouseScrollDelta::LineDelta(dx, dy) => (dx * WHEEL_LINE_PX, dy * WHEEL_LINE_PX),
        MouseScrollDelta::PixelDelta(p) => (p.x as f32 / s, p.y as f32 / s),
    }
}

fn map_button(b: MouseButton) -> PointerButton {
    match b {
        MouseButton::Left => PointerButton::Left,
        MouseButton::Right => PointerButton::Right,
        MouseButton::Middle => PointerButton::Middle,
        MouseButton::Back => PointerButton::Back,
        MouseButton::Forward => PointerButton::Forward,
        MouseButton::Other(n) => PointerButton::Other(n),
    }
}

/// winit 逻辑键 → Era 键名。命名键走固定表，字符键按 [`KeyName::Char`] 归一。
pub fn key_name(key: &Key) -> Option<KeyName> {
    match key {
        Key::Named(named) => named_key(*named),
        Key::Character(s) => s.chars().next().map(KeyName::Char),
        _ => None,
    }
}

fn named_key(k: NamedKey) -> Option<KeyName> {
    Some(match k {
        NamedKey::Enter => KeyName::Enter,
        NamedKey::Escape => KeyName::Escape,
        NamedKey::Space => KeyName::Space,
        NamedKey::Tab => KeyName::Tab,
        NamedKey::Backspace => KeyName::Backspace,
        NamedKey::Delete => KeyName::Delete,
        NamedKey::Insert => KeyName::Insert,
        NamedKey::Home => KeyName::Home,
        NamedKey::End => KeyName::End,
        NamedKey::PageUp => KeyName::PageUp,
        NamedKey::PageDown => KeyName::PageDown,
        NamedKey::ArrowUp => KeyName::Up,
        NamedKey::ArrowDown => KeyName::Down,
        NamedKey::ArrowLeft => KeyName::Left,
        NamedKey::ArrowRight => KeyName::Right,
        NamedKey::F1 => KeyName::F(1),
        NamedKey::F2 => KeyName::F(2),
        NamedKey::F3 => KeyName::F(3),
        NamedKey::F4 => KeyName::F(4),
        NamedKey::F5 => KeyName::F(5),
        NamedKey::F6 => KeyName::F(6),
        NamedKey::F7 => KeyName::F(7),
        NamedKey::F8 => KeyName::F(8),
        NamedKey::F9 => KeyName::F(9),
        NamedKey::F10 => KeyName::F(10),
        NamedKey::F11 => KeyName::F(11),
        NamedKey::F12 => KeyName::F(12),
        _ => return None,
    })
}

// ---------------------------------------------------------------------------
// 脚本回放（无人值守验证换算）
// ---------------------------------------------------------------------------

/// 脚本里的一条原始事件（坐标是**表面像素**，由宿主按取景逆映射）。
#[derive(Clone, Debug, PartialEq)]
pub enum ScriptEvent {
    Move(f32, f32),
    Button {
        button: PointerButton,
        pressed: bool,
        at: Option<(f32, f32)>,
    },
    /// 滚轮行数（正 = 向下）。
    Wheel { at: Option<(f32, f32)>, lines: (f32, f32) },
    Key { name: String, pressed: bool },
    Text(String),
    Focus(bool),
}

/// 解析脚本。一行一条，`#` 起注释；空行忽略。
///
/// ```text
/// move 640 360
/// down            # 左键按下（用当前指针）
/// up
/// rclick 100 20   # 右击（按下+抬起）
/// wheel 0 3       # 在当前指针处向下滚 3 行
/// key enter down
/// text 开始游戏
/// ```
pub fn parse_script(text: &str) -> Result<Vec<ScriptEvent>, String> {
    let mut out = Vec::new();
    for (i, raw) in text.lines().enumerate() {
        let line = raw.split('#').next().unwrap_or("").trim();
        if line.is_empty() {
            continue;
        }
        let mut it = line.split_whitespace();
        let head = it.next().unwrap_or("");
        let at = |it: &mut std::str::SplitWhitespace<'_>| -> Result<Option<(f32, f32)>, String> {
            let x = it.next();
            let y = it.next();
            match (x, y) {
                (None, None) => Ok(None),
                (Some(x), Some(y)) => Ok(Some((
                    x.parse().map_err(|_| format!("第 {} 行：x 不是数字", i + 1))?,
                    y.parse().map_err(|_| format!("第 {} 行：y 不是数字", i + 1))?,
                ))),
                _ => Err(format!("第 {} 行：坐标要给 x 与 y 两个数", i + 1)),
            }
        };
        let ev = match head.to_ascii_lowercase().as_str() {
            "move" => {
                let p = at(&mut it)?.ok_or(format!("第 {} 行：move 需要 x y", i + 1))?;
                ScriptEvent::Move(p.0, p.1)
            }
            "down" | "up" => ScriptEvent::Button {
                button: PointerButton::Left,
                pressed: head.eq_ignore_ascii_case("down"),
                at: at(&mut it)?,
            },
            "click" | "rclick" | "mclick" => {
                let button = match head.to_ascii_lowercase().as_str() {
                    "rclick" => PointerButton::Right,
                    "mclick" => PointerButton::Middle,
                    _ => PointerButton::Left,
                };
                // 一次点击 = 按下 + 抬起两条，位置相同。
                let p = at(&mut it)?;
                out.push(ScriptEvent::Button {
                    button,
                    pressed: true,
                    at: p,
                });
                ScriptEvent::Button {
                    button,
                    pressed: false,
                    at: p,
                }
            }
            "wheel" => {
                let nums = it
                    .map(|t| {
                        t.parse::<f32>()
                            .map_err(|_| format!("第 {} 行：滚轮参数不是数字", i + 1))
                    })
                    .collect::<Result<Vec<f32>, String>>()?;
                let (at, lines) = match nums.len() {
                    // wheel <dx> <dy>
                    2 => (None, (nums[0], nums[1])),
                    // wheel <x> <y> <dx> <dy>
                    4 => (Some((nums[0], nums[1])), (nums[2], nums[3])),
                    _ => {
                        return Err(format!(
                            "第 {} 行：wheel 需要 2 个数（dx dy）或 4 个（x y dx dy）",
                            i + 1
                        ))
                    }
                };
                ScriptEvent::Wheel { at, lines }
            }
            "key" => {
                let name = it.next().ok_or(format!("第 {} 行：key 需要键名", i + 1))?;
                let pressed = !matches!(it.next(), Some("up"));
                ScriptEvent::Key {
                    name: name.to_string(),
                    pressed,
                }
            }
            "text" => {
                let rest = line[4..].trim();
                ScriptEvent::Text(rest.to_string())
            }
            "focus" => ScriptEvent::Focus(it.next() != Some("0")),
            other => return Err(format!("第 {} 行：未知指令 {other}", i + 1)),
        };
        out.push(ev);
    }
    Ok(out)
}

/// 按取景把脚本事件解析成宿主输入（表面像素 → 逻辑坐标）。
///
/// `at = None` 的按钮/滚轮用脚本里**最后出现的指针位置**（与真实输入同语义）。
pub fn resolve(script: &[ScriptEvent], framing: &Framing) -> Result<Vec<HostInput>, String> {
    let mut out = Vec::with_capacity(script.len());
    let mut pointer = (0.0f32, 0.0f32);
    for ev in script {
        match ev {
            ScriptEvent::Move(px, py) => {
                let (x, y) = framing.to_logical(*px, *py);
                pointer = (x, y);
                out.push(HostInput::Pointer { x, y });
            }
            ScriptEvent::Button {
                button,
                pressed,
                at,
            } => {
                if let Some((px, py)) = at {
                    pointer = framing.to_logical(*px, *py);
                }
                out.push(HostInput::Button {
                    x: pointer.0,
                    y: pointer.1,
                    button: *button,
                    pressed: *pressed,
                });
            }
            ScriptEvent::Wheel { at, lines } => {
                if let Some((px, py)) = at {
                    pointer = framing.to_logical(*px, *py);
                }
                // 一行 = `WHEEL_LINE_PX` **逻辑**像素：滚轮语义在逻辑空间里定死，
                // 不随表面缩放折算（否则高 DPI 档同一次滚动只滚一半内容）。
                out.push(HostInput::Wheel {
                    x: pointer.0,
                    y: pointer.1,
                    dx: lines.0 * WHEEL_LINE_PX,
                    dy: lines.1 * WHEEL_LINE_PX,
                });
            }
            ScriptEvent::Key { name, pressed } => {
                let key = KeyName::parse(name)
                    .ok_or_else(|| format!("未知键名 {name}（Era 名表：Enter/PageUp/D0/F1…）"))?;
                out.push(HostInput::Key {
                    key,
                    pressed: *pressed,
                    repeat: false,
                });
            }
            ScriptEvent::Text(t) => out.push(HostInput::Text { text: t.clone() }),
            ScriptEvent::Focus(f) => out.push(HostInput::Focus { focused: *f }),
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::framing::Rect;

    fn framing(content: Rect, surface: (u32, u32)) -> Framing {
        Framing::fit(content, surface)
    }

    #[test]
    fn script_coordinates_are_invariant_across_surfaces() {
        // 同一逻辑位置在 1x / 2x 表面上被点成不同的**表面像素**；换算成逻辑坐标后必须一致。
        // 滚轮同理：脚本里的「行」是逻辑语义，两种表面下折算出的逻辑像素也要一致。
        let content = Rect::new(0.0, 0.0, 640.0, 360.0);
        let run = |surface: (u32, u32), s: f32| -> Vec<HostInput> {
            let (px, py) = (320.0 * s, 180.0 * s);
            let script = parse_script(&format!(
                "move {px} {py}\nclick {px} {py}\nwheel {px} {py} 0 2\nkey enter down\ntext 开始\n"
            ))
            .unwrap();
            resolve(&script, &framing(content, surface)).unwrap()
        };        let one = run((640, 360), 1.0);
        let two = run((1280, 720), 2.0);
        assert_eq!(one.len(), two.len());
        for (a, b) in one.iter().zip(two.iter()) {
            match (a, b) {
                (HostInput::Pointer { x: ax, y: ay }, HostInput::Pointer { x: bx, y: by }) => {
                    assert!((ax - bx).abs() < 0.01 && (ay - by).abs() < 0.01, "{a:?} vs {b:?}");
                }
                (HostInput::Button { x: ax, y: ay, .. }, HostInput::Button { x: bx, y: by, .. }) => {
                    assert!((ax - bx).abs() < 0.01 && (ay - by).abs() < 0.01, "{a:?} vs {b:?}");
                }
                (
                    HostInput::Wheel { x: ax, y: ay, dy: ad, .. },
                    HostInput::Wheel { x: bx, y: by, dy: bd, .. },
                ) => {
                    assert!((ax - bx).abs() < 0.01 && (ay - by).abs() < 0.01, "{a:?} vs {b:?}");
                    // 滚轮语义在逻辑空间：同一次「滚 2 行」在两个表面档下折出的逻辑像素相同。
                    assert!((ad - bd).abs() < 0.01, "{ad} vs {bd}");
                }
                _ => assert_eq!(a, b),
            }
        }
    }

    #[test]
    fn letterboxed_points_map_inside_content() {
        // 1920x1200 里内容 1280x720 @1.5，上下各 60 留边：设备 y=60 对应逻辑 y=0。
        let f = framing(Rect::new(0.0, 0.0, 1280.0, 720.0), (1920, 1200));
        let (x, y) = f.to_logical(960.0, 60.0);
        assert!((x - 640.0).abs() < 0.01 && y.abs() < 0.01, "{x},{y}");
    }

    #[test]
    fn click_makes_press_and_release_at_same_point() {
        let script = parse_script("rclick 10 20").unwrap();
        let out = resolve(&script, &Framing::identity((100, 100))).unwrap();
        assert_eq!(out.len(), 2);
        match (&out[0], &out[1]) {
            (
                HostInput::Button {
                    button: b1,
                    pressed: p1,
                    x: x1,
                    y: y1,
                },
                HostInput::Button {
                    button: b2,
                    pressed: p2,
                    x: x2,
                    y: y2,
                },
            ) => {
                assert_eq!((b1, b2), (&PointerButton::Right, &PointerButton::Right));
                assert!(*p1 && !*p2);
                assert_eq!((x1, y1), (x2, y2));
            }
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn wheel_lines_become_logical_pixels() {
        let script = parse_script("wheel 0 3").unwrap();
        let out = resolve(&script, &Framing::identity((100, 100))).unwrap();
        match &out[0] {
            HostInput::Wheel { dy, .. } => assert!((*dy - 3.0 * WHEEL_LINE_PX).abs() < 0.01),
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn era_key_names_round_trip() {
        for (name, expect) in [
            ("enter", "Enter"),
            ("PAGEUP", "PageUp"),
            ("f5", "F5"),
            ("a", "A"),
            ("D0", "D0"),
        ] {
            let k = KeyName::parse(name).unwrap();
            assert_eq!(k.as_str(), expect, "{name}");
        }
        assert!(KeyName::parse("f25").is_none());
        assert!(KeyName::parse("碁").is_none());
    }

    #[test]
    fn parse_rejects_unknown_directive_and_bad_numbers() {
        assert!(parse_script("teleport 1 2").is_err());
        assert!(parse_script("move abc 1").is_err());
        assert!(parse_script("move 1").is_err());
        assert!(parse_script("wheel 1 2 3").is_err());
    }

    #[test]
    fn comments_and_blank_lines_are_skipped() {
        let script = parse_script("# 头部说明\n\nmove 5 5  # 注释\n").unwrap();
        assert_eq!(script.len(), 1);
    }
}
