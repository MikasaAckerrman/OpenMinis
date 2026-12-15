//! [P5-context-native] Request parsing + canonical response writing for the
//! five context ops. The schema is documented in `mod.rs`.

use super::budget::{
    estimate_of_chars, policy_for_context_window, reserve_tokens, threshold, ContextPolicy,
};
use super::image_diet::{self, ImageRef, Part};
use super::json::{self, Json};
use super::live_diet::{self, Message, Role, ToolCall};
use super::{ContextError, OP_BUDGET, OP_ESTIMATE, OP_IMAGE_DIET, OP_LIVE_DIET, OP_POLICY};

pub(crate) fn dispatch(op: i32, root: &Json) -> Result<Vec<u8>, ContextError> {
    if !matches!(root, Json::Obj(_)) {
        return Err(ContextError::BadInput("root"));
    }
    match op {
        OP_ESTIMATE => op_estimate(root),
        OP_BUDGET => op_budget(root),
        OP_POLICY => op_policy(root),
        OP_LIVE_DIET => op_live_diet(root),
        OP_IMAGE_DIET => op_image_diet(root),
        other => Err(ContextError::BadOp(other)),
    }
}

fn i32_from(v: &Json) -> Option<i32> {
    i32::try_from(v.as_i64()?).ok()
}

fn req_i32(obj: &Json, key: &'static str) -> Result<i32, ContextError> {
    match obj.get(key) {
        Some(v) => i32_from(v).ok_or(ContextError::BadInput(key)),
        None => Err(ContextError::BadInput(key)),
    }
}

fn opt_i32(obj: &Json, key: &'static str, default: i32) -> Result<i32, ContextError> {
    match obj.get(key) {
        None | Some(Json::Null) => Ok(default),
        Some(v) => i32_from(v).ok_or(ContextError::BadInput(key)),
    }
}

fn opt_str_or_empty(obj: &Json, key: &'static str) -> Result<String, ContextError> {
    match obj.get(key) {
        None | Some(Json::Null) => Ok(String::new()),
        Some(Json::Str(s)) => Ok(s.clone()),
        _ => Err(ContextError::BadInput(key)),
    }
}

fn opt_nullable_str(obj: &Json, key: &'static str) -> Result<Option<String>, ContextError> {
    match obj.get(key) {
        None | Some(Json::Null) => Ok(None),
        Some(Json::Str(s)) => Ok(Some(s.clone())),
        _ => Err(ContextError::BadInput(key)),
    }
}

fn opt_bool(obj: &Json, key: &'static str, default: bool) -> Result<bool, ContextError> {
    match obj.get(key) {
        None | Some(Json::Null) => Ok(default),
        Some(Json::Bool(b)) => Ok(*b),
        _ => Err(ContextError::BadInput(key)),
    }
}

fn op_estimate(root: &Json) -> Result<Vec<u8>, ContextError> {
    let chars = match root.get("chars") {
        Some(v) => v.as_i64().ok_or(ContextError::BadInput("chars"))?,
        None => return Err(ContextError::BadInput("chars")),
    };
    let tokens = estimate_of_chars(chars);
    Ok(format!("{{\"tokens\":{tokens}}}").into_bytes())
}

fn op_budget(root: &Json) -> Result<Vec<u8>, ContextError> {
    let window = req_i32(root, "window")?;
    let max_output = opt_i32(root, "maxOutputTokens", 0)?;
    let reserve = reserve_tokens(window, max_output);
    let t = threshold(window, max_output);
    Ok(format!("{{\"reserve\":{reserve},\"threshold\":{t}}}").into_bytes())
}

fn op_policy(root: &Json) -> Result<Vec<u8>, ContextError> {
    let window = req_i32(root, "contextWindow")?;
    let max_output = opt_i32(root, "maxOutputTokens", 0)?;
    let estimated = opt_i32(root, "estimatedTokens", 0)?;
    let p = policy_for_context_window(window, max_output);
    let check = p.check(estimated, window).as_str();
    let warning = p.check_warning(estimated, window).as_str();
    let should_offload = p.should_offload(estimated);
    Ok(policy_json(&p, check, warning, should_offload).into_bytes())
}

fn policy_json(p: &ContextPolicy, check: &str, warning: &str, should_offload: bool) -> String {
    format!(
        "{{\"offloadThreshold\":{},\"offloadTarget\":{},\"compactThreshold\":{},\
         \"autoCompactThreshold\":{},\"exhaustedOnly\":{},\"manualCompactAllowed\":{},\
         \"check\":\"{}\",\"checkWarning\":\"{}\",\"shouldOffload\":{}}}",
        p.offload_threshold,
        p.offload_target,
        p.compact_threshold,
        p.auto_compact_threshold,
        p.exhausted_only,
        p.manual_compact_allowed,
        check,
        warning,
        should_offload,
    )
}

fn op_live_diet(root: &Json) -> Result<Vec<u8>, ContextError> {
    let keep = opt_i32(
        root,
        "keepRecentGroups",
        live_diet::DEFAULT_KEEP_RECENT_GROUPS,
    )?;
    let min_chars = opt_i32(
        root,
        "minCharsToClear",
        live_diet::DEFAULT_MIN_CHARS_TO_CLEAR,
    )?;
    let arr = match root.get("messages") {
        Some(Json::Arr(a)) => a.as_slice(),
        _ => return Err(ContextError::BadInput("messages")),
    };
    let mut messages: Vec<Message> = Vec::with_capacity(arr.len());
    for m in arr {
        if !matches!(m, Json::Obj(_)) {
            return Err(ContextError::BadInput("message"));
        }
        let role_s = match m.get("role") {
            Some(Json::Str(s)) => s.as_str(),
            _ => return Err(ContextError::BadInput("role")),
        };
        let role = Role::parse(role_s).ok_or(ContextError::BadInput("role"))?;
        let mut tool_calls: Vec<ToolCall> = Vec::new();
        if let Some(tc) = m.get("toolCalls") {
            if !matches!(tc, Json::Null) {
                let calls = tc.as_array().ok_or(ContextError::BadInput("toolCalls"))?;
                for call in calls {
                    if !matches!(call, Json::Obj(_)) {
                        return Err(ContextError::BadInput("toolCall"));
                    }
                    let id = match call.get("id") {
                        Some(Json::Str(s)) => s.clone(),
                        _ => return Err(ContextError::BadInput("toolCall.id")),
                    };
                    let args_json = match call.get("argsJson") {
                        Some(Json::Str(s)) => s.clone(),
                        _ => return Err(ContextError::BadInput("toolCall.argsJson")),
                    };
                    tool_calls.push(ToolCall { id, args_json });
                }
            }
        }
        let text = opt_str_or_empty(m, "text")?;
        let tool_call_id = opt_nullable_str(m, "toolCallId")?;
        let tool_failed = opt_bool(m, "toolFailed", false)?;
        messages.push(Message {
            role,
            tool_calls,
            text,
            tool_call_id,
            tool_failed,
        });
    }
    let view = live_diet::view(&messages, keep, min_chars)?;
    Ok(write_live_diet(&view))
}

fn write_live_diet(v: &live_diet::View) -> Vec<u8> {
    let mut out: Vec<u8> = Vec::new();
    let chars_saved = v.result_chars_before.wrapping_sub(v.result_chars_after);
    out.extend_from_slice(
        format!(
            "{{\"groupsTotal\":{},\"groupsKept\":{},\"cleared\":{},\"keptOld\":{},\
             \"resultCharsBefore\":{},\"resultCharsAfter\":{},\"charsSaved\":{},\"edits\":[",
            v.groups_total,
            v.groups_kept,
            v.cleared,
            v.kept_old,
            v.result_chars_before,
            v.result_chars_after,
            chars_saved,
        )
        .as_bytes(),
    );
    for (i, e) in v.edits.iter().enumerate() {
        if i > 0 {
            out.push(b',');
        }
        out.extend_from_slice(format!("{{\"index\":{},\"text\":", e.index).as_bytes());
        json::write_string(&mut out, &e.text);
        out.push(b'}');
    }
    out.extend_from_slice(b"]}");
    out
}

fn op_image_diet(root: &Json) -> Result<Vec<u8>, ContextError> {
    let keep = opt_i32(
        root,
        "keepRecentImages",
        image_diet::DEFAULT_KEEP_RECENT_IMAGES,
    )?;
    let current = opt_i32(root, "currentImageCount", 0)?;
    let arr = match root.get("messages") {
        Some(Json::Arr(a)) => a.as_slice(),
        _ => return Err(ContextError::BadInput("messages")),
    };
    let mut messages: Vec<image_diet::Message> = Vec::with_capacity(arr.len());
    for m in arr {
        if !matches!(m, Json::Obj(_)) {
            return Err(ContextError::BadInput("message"));
        }
        let parts_json: &[Json] = match m.get("contentParts") {
            None | Some(Json::Null) => &[],
            Some(Json::Arr(a)) => a.as_slice(),
            _ => return Err(ContextError::BadInput("contentParts")),
        };
        let mut parts: Vec<Part> = Vec::with_capacity(parts_json.len());
        for p in parts_json {
            if !matches!(p, Json::Obj(_)) {
                return Err(ContextError::BadInput("part"));
            }
            let kind = match p.get("kind") {
                Some(Json::Str(s)) => s.as_str(),
                _ => return Err(ContextError::BadInput("part.kind")),
            };
            let part = match kind {
                "TEXT" | "TOOL_USE" => Part::Other,
                "IMAGE_DATA" => Part::ImageData {
                    data_len: req_i32(p, "dataLen")?,
                    linux_path: opt_nullable_str(p, "linuxPath")?,
                },
                "TOOL_RESULT" => {
                    let has_image = match p.get("hasImage") {
                        None | Some(Json::Null) => false,
                        Some(Json::Bool(b)) => *b,
                        Some(_) => return Err(ContextError::BadInput("hasImage")),
                    };
                    if has_image {
                        Part::ToolResult {
                            image: Some(ImageRef {
                                data_len: req_i32(p, "imageDataLen")?,
                                linux_path: opt_nullable_str(p, "imageLinuxPath")?,
                            }),
                        }
                    } else {
                        Part::ToolResult { image: None }
                    }
                }
                _ => return Err(ContextError::BadInput("part.kind")),
            };
            parts.push(part);
        }
        messages.push(image_diet::Message { parts });
    }
    let view = image_diet::view(&messages, keep, current)?;
    Ok(write_image_diet(&view))
}

fn write_image_diet(v: &image_diet::View) -> Vec<u8> {
    let mut out: Vec<u8> = Vec::new();
    out.extend_from_slice(
        format!(
            "{{\"imagesTotal\":{},\"imagesKept\":{},\"imagesElided\":{},\
             \"currentImagesKept\":{},\"bytesElided\":{},\"edits\":[",
            v.images_total,
            v.images_kept,
            v.images_elided,
            v.current_images_kept,
            v.bytes_elided,
        )
        .as_bytes(),
    );
    for (i, e) in v.edits.iter().enumerate() {
        if i > 0 {
            out.push(b',');
        }
        out.extend_from_slice(
            format!(
                "{{\"msg\":{},\"part\":{},\"kind\":\"{}\",\"bytes\":{},\"placeholder\":",
                e.msg, e.part, e.kind, e.bytes
            )
            .as_bytes(),
        );
        json::write_string(&mut out, &e.placeholder);
        out.push(b'}');
    }
    out.extend_from_slice(b"]}");
    out
}
