use serde::Deserialize;

// scrcpy v3.1 control message types
const TYPE_INJECT_KEYCODE: u8 = 0;
const TYPE_INJECT_TEXT: u8 = 1;
const TYPE_INJECT_TOUCH_EVENT: u8 = 2;
const TYPE_INJECT_SCROLL_EVENT: u8 = 3;
const TYPE_BACK_OR_SCREEN_ON: u8 = 4;
const TYPE_SET_CLIPBOARD: u8 = 9;
const TYPE_SET_DISPLAY_POWER: u8 = 10;
const TYPE_UHID_CREATE: u8 = 12;
const TYPE_UHID_INPUT: u8 = 13;

pub const UHID_TOUCH_ID: u16 = 1;
pub const UHID_KEYBOARD_ID: u16 = 2;
pub const UHID_CONSUMER_ID: u16 = 3;

// Standard USB HID Consumer Control (16-bit usage code, 2-byte LE input report)
// Natively maps AC Home (0x0223), AC Back (0x0224), Vol+/- (0x00E9/0x00EA), Power (0x0030) in Linux/Android
const UHID_CONSUMER_REPORT_DESC: &[u8] = &[
    0x05, 0x0C, // Usage Page (Consumer)
    0x09, 0x01, // Usage (Consumer Control)
    0xA1, 0x01, // Collection (Application)
    0x19, 0x00, //   Usage Minimum (0x0000)
    0x2A, 0xFF, 0x03, // Usage Maximum (0x03FF)
    0x15, 0x00, //   Logical Minimum (0)
    0x26, 0xFF, 0x03, // Logical Maximum (0x03FF)
    0x75, 0x10, //   Report Size (16)
    0x95, 0x01, //   Report Count (1)
    0x81, 0x00, //   Input (Data,Array,Abs)
    0xC0, // End Collection
];

// Standard USB HID Multi-Touch Screen Digitizer (no Feature report -> avoids UHID_GET_REPORT timeout
// and lets Linux hid-multitouch enable full Protocol B slots + INPUT_PROP_DIRECT -> Android TOUCH_SCREEN)
// 7-byte Input Report: [tip_switch(1b)+in_range(1b)+pad(6b), contact_id(u8), x(u16 LE 0..32767), y(u16 LE 0..32767), contact_count(u8)]
const UHID_TOUCH_REPORT_DESC: &[u8] = &[
    0x05, 0x0D, // Usage Page (Digitizers)
    0x09, 0x04, // Usage (Touch Screen)
    0xA1, 0x01, // Collection (Application)
    0x09, 0x22, //   Usage (Finger)
    0xA1, 0x02, //   Collection (Logical)
    0x09, 0x42, //     Usage (Tip Switch)
    0x09, 0x32, //     Usage (In Range)
    0x15, 0x00, //     Logical Minimum (0)
    0x25, 0x01, //     Logical Maximum (1)
    0x75, 0x01, //     Report Size (1)
    0x95, 0x02, //     Report Count (2)
    0x81, 0x02, //     Input (Data,Var,Abs)
    0x75, 0x06, //     Report Size (6)
    0x95, 0x01, //     Report Count (1)
    0x81, 0x03, //     Input (Const,Var,Abs) - padding
    0x09, 0x51, //     Usage (Contact Identifier)
    0x75, 0x08, //     Report Size (8)
    0x95, 0x01, //     Report Count (1)
    0x15, 0x00, //     Logical Minimum (0)
    0x25, 0x7F, //     Logical Maximum (127)
    0x81, 0x02, //     Input (Data,Var,Abs)
    0x05, 0x01, //     Usage Page (Generic Desktop)
    0x09, 0x30, //     Usage (X)
    0x09, 0x31, //     Usage (Y)
    0x16, 0x00, 0x00, // Logical Minimum (0)
    0x26, 0xFF, 0x7F, // Logical Maximum (32767)
    0x75, 0x10, //     Report Size (16)
    0x95, 0x02, //     Report Count (2)
    0x81, 0x02, //     Input (Data,Var,Abs)
    0xC0, //   End Collection (Logical)
    0x05, 0x0D, //   Usage Page (Digitizers)
    0x09, 0x54, //   Usage (Contact Count)
    0x15, 0x00, //   Logical Minimum (0)
    0x25, 0x0A, //   Logical Maximum (10)
    0x75, 0x08, //   Report Size (8)
    0x95, 0x01, //   Report Count (1)
    0x81, 0x02, //   Input (Data,Var,Abs)
    0xC0, // End Collection (Application)
];

// Standard USB HID Boot Keyboard (8-byte input report)
const UHID_KEYBOARD_REPORT_DESC: &[u8] = &[
    0x05, 0x01, // Usage Page (Generic Desktop)
    0x09, 0x06, // Usage (Keyboard)
    0xA1, 0x01, // Collection (Application)
    0x05, 0x07, //   Usage Page (Keyboard/Keypad)
    0x19, 0xE0, //   Usage Minimum (Left Control)
    0x29, 0xE7, //   Usage Maximum (Right GUI)
    0x15, 0x00, //   Logical Minimum (0)
    0x25, 0x01, //   Logical Maximum (1)
    0x75, 0x01, //   Report Size (1)
    0x95, 0x08, //   Report Count (8)
    0x81, 0x02, //   Input (Data,Var,Abs) - Modifiers
    0x95, 0x01, //   Report Count (1)
    0x75, 0x08, //   Report Size (8)
    0x81, 0x01, //   Input (Const) - Reserved
    0x95, 0x06, //   Report Count (6)
    0x75, 0x08, //   Report Size (8)
    0x15, 0x00, //   Logical Minimum (0)
    0x25, 0x65, //   Logical Maximum (101)
    0x05, 0x07, //   Usage Page (Keyboard/Keypad)
    0x19, 0x00, //   Usage Minimum (0)
    0x29, 0x65, //   Usage Maximum (101)
    0x81, 0x00, //   Input (Data,Array) - Keys
    0xC0, // End Collection
];

// Pointer ID used by scrcpy for generic touchscreen finger (-2i64, SOURCE_TOUCHSCREEN)
const POINTER_ID_GENERIC_FINGER: i64 = -2;

#[derive(Debug, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum MirrorControlCommand {
    Touch {
        action: u8, // 0 = DOWN, 1 = UP, 2 = MOVE
        x: i32,
        y: i32,
        width: u16,
        height: u16,
    },
    Scroll {
        x: i32,
        y: i32,
        width: u16,
        height: u16,
        hscroll: f32, // normalized [-1.0, 1.0]
        vscroll: f32, // normalized [-1.0, 1.0]
    },
    Keycode {
        action: u8, // 0 = DOWN, 1 = UP
        keycode: u32,
        #[serde(default)]
        metastate: u32,
    },
    KeyTap {
        keycode: u32,
        #[serde(default)]
        metastate: u32,
    },
    Text {
        text: String,
    },
    PasteText {
        text: String,
    },
    BackOrScreenOn,
    DisplayPower {
        on: bool,
    },
}

pub fn encode_control_commands(
    cmd: MirrorControlCommand,
    seq: u64,
    use_uhid: bool,
) -> Vec<Vec<u8>> {
    if use_uhid {
        match cmd {
            MirrorControlCommand::Touch {
                action,
                x,
                y,
                width,
                height,
            } => return encode_uhid_touch_packets(action, x, y, width, height),
            MirrorControlCommand::BackOrScreenOn => {
                // Consumer AC Back (0x0224) -> native Android KEYCODE_BACK
                return encode_uhid_consumer_tap(0x0224);
            }
            MirrorControlCommand::KeyTap { keycode, .. } => {
                if let Some(usage) = android_keycode_to_consumer(keycode) {
                    return encode_uhid_consumer_tap(usage);
                }
                if let Some((mods, hid_key)) = android_keycode_to_hid(keycode) {
                    return encode_uhid_key_tap(mods, hid_key);
                }
            }
            MirrorControlCommand::Text { text } => {
                let mut packets = Vec::new();
                for ch in text.chars() {
                    if let Some((mods, hid_key)) = ascii_char_to_hid(ch) {
                        packets.extend(encode_uhid_key_tap(mods, hid_key));
                    }
                }
                return packets;
            }
            MirrorControlCommand::PasteText { text } => {
                if text.is_empty() {
                    return vec![];
                }
                // Set clipboard with paste=false (avoids INJECT_EVENTS) then trigger UHID Ctrl+V (0x01, 0x19)
                let mut packets = vec![encode_set_clipboard(seq, &text, false)];
                packets.extend(encode_uhid_key_tap(0x01, 0x19));
                return packets;
            }
            _ => {}
        }
    }

    match cmd {
        MirrorControlCommand::Touch {
            action,
            x,
            y,
            width,
            height,
        } => vec![encode_touch(action, x, y, width, height)],
        MirrorControlCommand::Scroll {
            x,
            y,
            width,
            height,
            hscroll,
            vscroll,
        } => vec![encode_scroll(x, y, width, height, hscroll, vscroll)],
        MirrorControlCommand::Keycode {
            action,
            keycode,
            metastate,
        } => vec![encode_keycode(action, keycode, 0, metastate)],
        MirrorControlCommand::KeyTap { keycode, metastate } => vec![
            encode_keycode(0, keycode, 0, metastate),
            encode_keycode(1, keycode, 0, metastate),
        ],
        MirrorControlCommand::Text { text } => {
            if text.is_empty() {
                vec![]
            } else {
                vec![encode_text(&text)]
            }
        }
        MirrorControlCommand::PasteText { text } => {
            if text.is_empty() {
                vec![]
            } else {
                vec![encode_set_clipboard(seq, &text, true)]
            }
        }
        MirrorControlCommand::BackOrScreenOn => vec![
            encode_back_or_screen_on(0),
            encode_back_or_screen_on(1),
        ],
        MirrorControlCommand::DisplayPower { on } => vec![encode_display_power(on)],
    }
}

pub fn encode_touch(action: u8, x: i32, y: i32, width: u16, height: u16) -> Vec<u8> {
    let mut buf = Vec::with_capacity(32);
    let is_up = action == 1;
    let pressure: u16 = if is_up { 0 } else { 0xFFFF };

    buf.push(TYPE_INJECT_TOUCH_EVENT);
    buf.push(action);
    buf.extend_from_slice(&POINTER_ID_GENERIC_FINGER.to_be_bytes());
    buf.extend_from_slice(&x.to_be_bytes());
    buf.extend_from_slice(&y.to_be_bytes());
    buf.extend_from_slice(&width.to_be_bytes());
    buf.extend_from_slice(&height.to_be_bytes());
    buf.extend_from_slice(&pressure.to_be_bytes());
    buf.extend_from_slice(&0u32.to_be_bytes()); // action_button = 0 for touchscreen finger
    buf.extend_from_slice(&0u32.to_be_bytes()); // buttons = 0 for touchscreen finger
    buf
}

fn float_to_i16_fixed(v: f32) -> i16 {
    let clamped = v.clamp(-1.0, 1.0);
    let scaled = (clamped * 32768.0).round();
    scaled.clamp(i16::MIN as f32, i16::MAX as f32) as i16
}

pub fn encode_scroll(
    x: i32,
    y: i32,
    width: u16,
    height: u16,
    hscroll: f32,
    vscroll: f32,
) -> Vec<u8> {
    let mut buf = Vec::with_capacity(21);
    buf.push(TYPE_INJECT_SCROLL_EVENT);
    buf.extend_from_slice(&x.to_be_bytes());
    buf.extend_from_slice(&y.to_be_bytes());
    buf.extend_from_slice(&width.to_be_bytes());
    buf.extend_from_slice(&height.to_be_bytes());
    buf.extend_from_slice(&float_to_i16_fixed(hscroll).to_be_bytes());
    buf.extend_from_slice(&float_to_i16_fixed(vscroll).to_be_bytes());
    buf.extend_from_slice(&0u32.to_be_bytes()); // buttons
    buf
}

pub fn encode_keycode(action: u8, keycode: u32, repeat: u32, metastate: u32) -> Vec<u8> {
    let mut buf = Vec::with_capacity(14);
    buf.push(TYPE_INJECT_KEYCODE);
    buf.push(action);
    buf.extend_from_slice(&keycode.to_be_bytes());
    buf.extend_from_slice(&repeat.to_be_bytes());
    buf.extend_from_slice(&metastate.to_be_bytes());
    buf
}

pub fn encode_text(text: &str) -> Vec<u8> {
    let mut end = text.len().min(300);
    while end > 0 && !text.is_char_boundary(end) {
        end -= 1;
    }
    let bytes = &text.as_bytes()[..end];
    let len = bytes.len() as u32;
    let mut buf = Vec::with_capacity(5 + bytes.len());
    buf.push(TYPE_INJECT_TEXT);
    buf.extend_from_slice(&len.to_be_bytes());
    buf.extend_from_slice(bytes);
    buf
}

pub fn encode_back_or_screen_on(action: u8) -> Vec<u8> {
    vec![TYPE_BACK_OR_SCREEN_ON, action]
}

pub fn encode_set_clipboard(sequence: u64, text: &str, paste: bool) -> Vec<u8> {
    let bytes = text.as_bytes();
    let len = bytes.len() as u32;
    let mut buf = Vec::with_capacity(14 + bytes.len());
    buf.push(TYPE_SET_CLIPBOARD);
    buf.extend_from_slice(&sequence.to_be_bytes());
    buf.push(if paste { 1u8 } else { 0u8 });
    buf.extend_from_slice(&len.to_be_bytes());
    buf.extend_from_slice(bytes);
    buf
}

pub fn encode_display_power(on: bool) -> Vec<u8> {
    vec![TYPE_SET_DISPLAY_POWER, if on { 1 } else { 0 }]
}

pub fn encode_uhid_create_touch() -> Vec<u8> {
    encode_uhid_create(
        UHID_TOUCH_ID,
        0x18D1,
        0x4EE1,
        "TinySync Touch",
        UHID_TOUCH_REPORT_DESC,
    )
}

pub fn encode_uhid_create_keyboard() -> Vec<u8> {
    encode_uhid_create(
        UHID_KEYBOARD_ID,
        0x18D1,
        0x4EE2,
        "TinySync Keyboard",
        UHID_KEYBOARD_REPORT_DESC,
    )
}

pub fn encode_uhid_create_consumer() -> Vec<u8> {
    encode_uhid_create(
        UHID_CONSUMER_ID,
        0x18D1,
        0x4EE3,
        "TinySync Keys",
        UHID_CONSUMER_REPORT_DESC,
    )
}

fn encode_uhid_create(
    id: u16,
    vendor_id: u16,
    product_id: u16,
    name: &str,
    report_desc: &[u8],
) -> Vec<u8> {
    let name_bytes = name.as_bytes();
    let name_len = name_bytes.len().min(127) as u8;
    let desc_len = report_desc.len() as u16;
    let mut buf = Vec::with_capacity(10 + name_len as usize + report_desc.len());
    buf.push(TYPE_UHID_CREATE);
    buf.extend_from_slice(&id.to_be_bytes());
    buf.extend_from_slice(&vendor_id.to_be_bytes());
    buf.extend_from_slice(&product_id.to_be_bytes());
    buf.push(name_len);
    buf.extend_from_slice(&name_bytes[..name_len as usize]);
    buf.extend_from_slice(&desc_len.to_be_bytes());
    buf.extend_from_slice(report_desc);
    buf
}

fn encode_uhid_input(id: u16, data: &[u8]) -> Vec<u8> {
    let mut buf = Vec::with_capacity(5 + data.len());
    buf.push(TYPE_UHID_INPUT);
    buf.extend_from_slice(&id.to_be_bytes());
    buf.extend_from_slice(&(data.len() as u16).to_be_bytes());
    buf.extend_from_slice(data);
    buf
}

pub fn encode_uhid_touch_packets(
    action: u8,
    x: i32,
    y: i32,
    width: u16,
    height: u16,
) -> Vec<Vec<u8>> {
    use std::sync::atomic::{AtomicU8, Ordering};
    static CURRENT_CONTACT_ID: AtomicU8 = AtomicU8::new(1);

    let max_x = (width as i32 - 1).max(1);
    let max_y = (height as i32 - 1).max(1);
    let abs_x = ((x.clamp(0, max_x) as i64 * 32767) / max_x as i64) as u16;
    let abs_y = ((y.clamp(0, max_y) as i64 * 32767) / max_y as i64) as u16;

    let contact_id = if action == 0 {
        let next = (CURRENT_CONTACT_ID.load(Ordering::Relaxed) % 126) + 1;
        CURRENT_CONTACT_ID.store(next, Ordering::Relaxed);
        next
    } else {
        CURRENT_CONTACT_ID.load(Ordering::Relaxed)
    };

    if action == 1 {
        // Release current contact slot, then send 0-contact idle frame
        let mut up_report = [0u8; 7];
        up_report[0] = 0x00;
        up_report[1] = contact_id;
        up_report[2..4].copy_from_slice(&abs_x.to_le_bytes());
        up_report[4..6].copy_from_slice(&abs_y.to_le_bytes());
        up_report[6] = 0x01;

        let mut idle_report = [0u8; 7];
        idle_report[2..4].copy_from_slice(&abs_x.to_le_bytes());
        idle_report[4..6].copy_from_slice(&abs_y.to_le_bytes());
        idle_report[6] = 0x00;

        vec![
            encode_uhid_input(UHID_TOUCH_ID, &up_report),
            encode_uhid_input(UHID_TOUCH_ID, &idle_report),
        ]
    } else {
        let mut report = [0u8; 7];
        report[0] = 0x03; // Tip Switch (bit 0) + In Range (bit 1)
        report[1] = contact_id;
        report[2..4].copy_from_slice(&abs_x.to_le_bytes());
        report[4..6].copy_from_slice(&abs_y.to_le_bytes());
        report[6] = 0x01;
        vec![encode_uhid_input(UHID_TOUCH_ID, &report)]
    }
}

fn encode_uhid_key_tap(mods: u8, hid_key: u8) -> Vec<Vec<u8>> {
    let down = [mods, 0, hid_key, 0, 0, 0, 0, 0];
    let up = [0u8; 8];
    vec![
        encode_uhid_input(UHID_KEYBOARD_ID, &down),
        encode_uhid_input(UHID_KEYBOARD_ID, &up),
    ]
}

fn encode_uhid_consumer_tap(usage: u16) -> Vec<Vec<u8>> {
    let down = usage.to_le_bytes();
    let up = [0u8; 2];
    vec![
        encode_uhid_input(UHID_CONSUMER_ID, &down),
        encode_uhid_input(UHID_CONSUMER_ID, &up),
    ]
}

fn android_keycode_to_consumer(keycode: u32) -> Option<u16> {
    match keycode {
        3 => Some(0x0223),   // KEYCODE_HOME -> AC Home
        4 => Some(0x0224),   // KEYCODE_BACK -> AC Back
        24 => Some(0x00E9),  // KEYCODE_VOLUME_UP -> Volume Increment
        25 => Some(0x00EA),  // KEYCODE_VOLUME_DOWN -> Volume Decrement
        26 => Some(0x0030),  // KEYCODE_POWER -> Power
        187 => Some(0x029F), // KEYCODE_APP_SWITCH -> AC Desktop Show All Windows (RECENT_APPS)
        _ => None,
    }
}

fn android_keycode_to_hid(keycode: u32) -> Option<(u8, u8)> {
    match keycode {
        19 => Some((0x00, 0x52)),  // DPAD_UP
        20 => Some((0x00, 0x51)),  // DPAD_DOWN
        21 => Some((0x00, 0x50)),  // DPAD_LEFT
        22 => Some((0x00, 0x4F)),  // DPAD_RIGHT
        61 => Some((0x00, 0x2B)),  // TAB
        66 => Some((0x00, 0x28)),  // ENTER
        67 => Some((0x00, 0x2A)),  // BACKSPACE
        112 => Some((0x00, 0x4C)), // FORWARD_DELETE
        122 => Some((0x00, 0x4A)), // MOVE_HOME
        123 => Some((0x00, 0x4D)), // MOVE_END
        _ => None,
    }
}

fn ascii_char_to_hid(ch: char) -> Option<(u8, u8)> {
    match ch {
        'a'..='z' => Some((0x00, 0x04 + (ch as u8 - b'a'))),
        'A'..='Z' => Some((0x02, 0x04 + (ch as u8 - b'A'))),
        '1'..='9' => Some((0x00, 0x1E + (ch as u8 - b'1'))),
        '0' => Some((0x00, 0x27)),
        ' ' => Some((0x00, 0x2C)),
        '-' => Some((0x00, 0x2D)),
        '_' => Some((0x02, 0x2D)),
        '=' => Some((0x00, 0x2E)),
        '+' => Some((0x02, 0x2E)),
        '[' => Some((0x00, 0x2F)),
        '{' => Some((0x02, 0x2F)),
        ']' => Some((0x00, 0x30)),
        '}' => Some((0x02, 0x30)),
        '\\' => Some((0x00, 0x31)),
        '|' => Some((0x02, 0x31)),
        ';' => Some((0x00, 0x33)),
        ':' => Some((0x02, 0x33)),
        '\'' => Some((0x00, 0x34)),
        '"' => Some((0x02, 0x34)),
        '`' => Some((0x00, 0x35)),
        '~' => Some((0x02, 0x35)),
        ',' => Some((0x00, 0x36)),
        '<' => Some((0x02, 0x36)),
        '.' => Some((0x00, 0x37)),
        '>' => Some((0x02, 0x37)),
        '/' => Some((0x00, 0x38)),
        '?' => Some((0x02, 0x38)),
        '!' => Some((0x02, 0x1E)),
        '@' => Some((0x02, 0x1F)),
        '#' => Some((0x02, 0x20)),
        '$' => Some((0x02, 0x21)),
        '%' => Some((0x02, 0x22)),
        '^' => Some((0x02, 0x23)),
        '&' => Some((0x02, 0x24)),
        '*' => Some((0x02, 0x25)),
        '(' => Some((0x02, 0x26)),
        ')' => Some((0x02, 0x27)),
        _ => None,
    }
}
