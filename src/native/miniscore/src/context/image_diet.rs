//! [P5-context-native] ImageCountDiet — the Rust twin of
//! `data/ImageCountDiet.kt` (P3 image-count diet).
//!
//! Only the newest `keep_recent_images` inline images ride the wire; older
//! ones become a text placeholder naming their `linuxPath` (or a re-attach
//! hint when no path was recorded). The LAST message is protected no matter
//! how many images it carries, and current-turn `imageParts` supplied outside
//! the history (`current_image_count`) are protected too and count against the
//! budget.
//!
//! The protocol carries image LENGTHS, not bytes: the response is a plan
//! (msg/part → placeholder) which Kotlin applies to its own parts, so a
//! 25 MB history never crosses JNI as base64/JSON. `bytesElided` is the raw
//! byte count of the replaced parts, exactly the Kotlin `View.bytesElided`.

use super::ContextError;

pub const DEFAULT_KEEP_RECENT_IMAGES: i32 = 5;
pub const MARKER_PREFIX: &str = "[old image elided to fit the wire image-count diet";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ImageRef {
    pub data_len: i32,
    pub linux_path: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Part {
    /// TEXT / TOOL_USE: not an image slot.
    Other,
    /// AgentContentPart.ImageData.
    ImageData {
        data_len: i32,
        linux_path: Option<String>,
    },
    /// AgentContentPart.ToolResult; `image` is Some iff `imageData != null`.
    ToolResult { image: Option<ImageRef> },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Message {
    pub parts: Vec<Part>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Edit {
    pub msg: i32,
    pub part: i32,
    /// "IMAGE_DATA" or "TOOL_RESULT" — which replacement Kotlin applies.
    pub kind: &'static str,
    pub bytes: i32,
    pub placeholder: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct View {
    pub images_total: i32,
    pub images_kept: i32,
    pub images_elided: i32,
    pub current_images_kept: i32,
    pub bytes_elided: i32,
    pub edits: Vec<Edit>,
}

struct Slot {
    msg: usize,
    part: usize,
    bytes: i32,
    linux_path: Option<String>,
    tool_result: bool,
}

/// The text the model sees instead of an older inline image. Mirrors
/// `ImageCountDiet.placeholder` byte-for-byte.
pub fn placeholder(linux_path: Option<&str>, bytes: i32) -> String {
    let kb = (((bytes as i64) + 1023) / 1024).max(1);
    let path = linux_path
        .map(|p| p.trim())
        .filter(|p| !p.is_empty())
        .map(|p| p.replace('\n', " ").replace('\r', " "));
    let where_part = match path {
        Some(p) => format!("; original at {p} — re-fetch with `read_image {p}` if needed"),
        None => "; original path unknown — re-attach the image if needed".to_string(),
    };
    format!("{MARKER_PREFIX} — {kb} KB inline image removed{where_part}]")
}

pub fn view(
    messages: &[Message],
    keep_recent_images: i32,
    current_image_count: i32,
) -> Result<View, ContextError> {
    let external = current_image_count.max(0);
    let current_msg_idx = messages.len() as i64 - 1;
    let mut slots: Vec<Slot> = Vec::new();
    for (mi, m) in messages.iter().enumerate() {
        for (pi, p) in m.parts.iter().enumerate() {
            match p {
                Part::ImageData {
                    data_len,
                    linux_path,
                } => {
                    if *data_len < 0 {
                        return Err(ContextError::BadInput("dataLen"));
                    }
                    slots.push(Slot {
                        msg: mi,
                        part: pi,
                        bytes: *data_len,
                        linux_path: linux_path.clone(),
                        tool_result: false,
                    });
                }
                Part::ToolResult { image: Some(img) } => {
                    if img.data_len < 0 {
                        return Err(ContextError::BadInput("imageDataLen"));
                    }
                    slots.push(Slot {
                        msg: mi,
                        part: pi,
                        bytes: img.data_len,
                        linux_path: img.linux_path.clone(),
                        tool_result: true,
                    });
                }
                _ => {}
            }
        }
    }

    let current_protected = slots
        .iter()
        .filter(|s| s.msg as i64 == current_msg_idx)
        .count() as i32
        + external;
    let total = slots.len() as i32 + external;
    if slots.is_empty() {
        return Ok(View {
            images_total: total,
            images_kept: total,
            images_elided: 0,
            current_images_kept: current_protected,
            bytes_elided: 0,
            edits: Vec::new(),
        });
    }

    // Walk newest -> oldest; the last message is protected (skipped). Older
    // images consume the remaining budget until it runs out, then elide.
    let mut elide = vec![false; slots.len()];
    let mut remaining = (keep_recent_images.max(0) - current_protected).max(0);
    let mut elided = 0i32;
    let mut bytes_elided = 0i32;
    for i in (0..slots.len()).rev() {
        if slots[i].msg as i64 == current_msg_idx {
            continue;
        }
        if remaining > 0 {
            remaining -= 1;
        } else {
            elide[i] = true;
            elided += 1;
            bytes_elided = bytes_elided.wrapping_add(slots[i].bytes);
        }
    }
    if elided == 0 {
        return Ok(View {
            images_total: total,
            images_kept: total,
            images_elided: 0,
            current_images_kept: current_protected,
            bytes_elided: 0,
            edits: Vec::new(),
        });
    }

    let mut edits = Vec::new();
    for (i, slot) in slots.iter().enumerate() {
        if !elide[i] {
            continue;
        }
        edits.push(Edit {
            msg: slot.msg as i32,
            part: slot.part as i32,
            kind: if slot.tool_result {
                "TOOL_RESULT"
            } else {
                "IMAGE_DATA"
            },
            bytes: slot.bytes,
            placeholder: placeholder(slot.linux_path.as_deref(), slot.bytes),
        });
    }

    Ok(View {
        images_total: total,
        images_kept: total - elided,
        images_elided: elided,
        current_images_kept: current_protected,
        bytes_elided,
        edits,
    })
}
