//! Android host only. No Dart VM, client session or generated bridge is started.
use crate::{flutter_ffi as api, ui_cm_interface as cm};
use hbb_common::config::{self, Config, LocalConfig};
use jni::{
    objects::{JObject, JString},
    sys::jstring,
    JNIEnv,
};
use serde_json::json;
use std::{collections::VecDeque, sync::Mutex};

// The shared session code is type checked, but the native host has no Dart
// event stream and exports no client bindings.
impl flutter_rust_bridge::rust2dart::IntoIntoDart<()> for api::EventToUI {
    fn into_into_dart(self) {}
}

static CHAT: Mutex<VecDeque<(i32, String)>> = Mutex::new(VecDeque::new());

pub fn receive_message(id: i32, text: String) {
    let mut messages = CHAT.lock().unwrap();
    if messages.len() == 64 {
        messages.pop_front();
    }
    messages.push_back((id, text.chars().take(4096).collect()));
}

fn online() -> bool {
    Config::get_option("stop-service") != "Y"
        && Config::get_key_confirmed()
        && config::get_online_state() > 0
}

fn set_local_if_changed(key: &str, value: &str) {
    if LocalConfig::get_option(key) != value {
        LocalConfig::set_option(key.to_owned(), value.to_owned());
    }
}

fn resolve_unattended_heartbeat(
    enabled: bool,
    ready: bool,
    root_available: bool,
    applied_status: &str,
    applied_error: &str,
    screen_capture_ready: bool,
    service_running: bool,
    accessibility_ready: bool,
    all_files_access_ready: bool,
) -> (&'static str, String) {
    if !enabled {
        return ("disabled", String::new());
    }
    if applied_status == "failed" {
        let error = if applied_error.is_empty() {
            "unattended_apply_failed"
        } else {
            applied_error
        };
        return ("failed", error.to_owned());
    }
    if !screen_capture_ready || !service_running {
        let error = if !applied_error.is_empty() {
            applied_error
        } else {
            "screen_capture_user_action_required"
        };
        let status = if root_available {
            "partial"
        } else {
            "pending_user_action"
        };
        return (status, error.to_owned());
    }
    if !ready {
        return ("partial", "id_server_not_connected".to_owned());
    }
    if !accessibility_ready {
        let error = if root_available {
            if applied_error.is_empty() {
                "accessibility_enable_failed"
            } else {
                applied_error
            }
        } else {
            "accessibility_user_action_required"
        };
        return ("partial", error.to_owned());
    }
    if !all_files_access_ready {
        let error = if root_available {
            if applied_error.is_empty() {
                "all_files_access_grant_failed"
            } else {
                applied_error
            }
        } else {
            "all_files_access_user_action_required"
        };
        return ("partial", error.to_owned());
    }
    if !applied_error.is_empty() && applied_status != "success" {
        let status = match applied_status {
            "pending_user_action" => "pending_user_action",
            _ => "partial",
        };
        return (status, applied_error.to_owned());
    }
    ("success", String::new())
}

// Report live runtime permissions combined with the last unattended root apply result.
pub(crate) fn update_heartbeat(payload: &mut serde_json::Value) {
    let ready = online();
    payload["server_profile_status"]["connected"] = json!(ready);
    let enabled =
        LocalConfig::get_option(crate::android_provisioning::UNATTENDED_ENABLED_OPTION) == "Y";
    let applied_status = LocalConfig::get_option("android-unattended-status");
    let applied_error = LocalConfig::get_option("android-unattended-last-error");
    let state = &mut payload["unattended_status"];
    let root_available = enabled && state["root_available"] == true;
    let (status, error) = resolve_unattended_heartbeat(
        enabled,
        ready,
        root_available,
        &applied_status,
        &applied_error,
        state["screen_capture_ready"] == true,
        state["service_running"] == true,
        state["accessibility_ready"] == true,
        state["all_files_access_ready"] == true,
    );
    state["status"] = json!(status);
    state["last_error"] = json!(error);
    if !enabled {
        state["root_executor"] = json!("");
        state["root_available"] = json!(false);
    }
}

fn unattended_policy() -> String {
    json!({
        "enabled": LocalConfig::get_option(crate::android_provisioning::UNATTENDED_ENABLED_OPTION) == "Y",
        "revision": LocalConfig::get_option(crate::android_provisioning::UNATTENDED_REVISION_OPTION),
        "rootCommand": LocalConfig::get_option(crate::android_provisioning::UNATTENDED_ROOT_OPTION),
    })
    .to_string()
}

fn status() -> String {
    let running = Config::get_option("stop-service") != "Y";
    let temporary = running
        && Config::get_option("approve-mode") != "click"
        && Config::get_option("verification-method") != "use-permanent-password";
    json!({
        "id": Config::get_id(),
        "online": online(),
        "running": running,
        "password": if temporary { api::main_get_temporary_password() } else { String::new() },
        "permanent": Config::has_permanent_password(),
        "mode": Config::get_option("verification-method"),
        "approval": Config::get_option("approve-mode"),
        "file": Config::get_option("enable-file-transfer") != "N",
        "audio": Config::get_option("enable-audio") != "N",
        "clipboard": Config::get_option("enable-clipboard") != "N",
        "managed": crate::android_provisioning::is_configured(),
        "revision": LocalConfig::get_option(crate::android_provisioning::POLICY_REVISION_OPTION),
        "unattendedRevision": LocalConfig::get_option(crate::android_provisioning::UNATTENDED_REVISION_OPTION),
        "unattended": LocalConfig::get_option(crate::android_provisioning::UNATTENDED_ENABLED_OPTION) == "Y",
        "unattendedRootCommand": LocalConfig::get_option(crate::android_provisioning::UNATTENDED_ROOT_OPTION),
        "unattendedStatus": LocalConfig::get_option("android-unattended-status"),
        "unattendedRootAvailable": LocalConfig::get_option("android-unattended-root-available") == "Y",
        "unattendedRootExecutor": LocalConfig::get_option("android-unattended-root-executor"),
        "unattendedLastError": LocalConfig::get_option("android-unattended-last-error"),
    }).to_string()
}

fn command(action: &str, id: i32, value: String) -> String {
    match action {
        "init" => {
            let Ok(args) = serde_json::from_str::<[String; 3]>(&value) else {
                return String::new();
            };
            let [dir, home, name] = args;
            api::main_device_name(name);
            api::main_set_home_dir(home);
            api::main_init(dir, String::new());
            config::HARD_SETTINGS
                .write()
                .unwrap()
                .insert("conn-type".into(), "incoming".into());
            // Wait for a fresh MediaProjection grant on every process start.
            api::main_stop_service();
        }
        "status" => return status(),
        "unattended-policy" => return unattended_policy(),
        "unattended-result" => {
            let Ok(parsed) = serde_json::from_str::<serde_json::Value>(&value) else {
                return String::new();
            };
            if let Some(status) = parsed["status"].as_str() {
                set_local_if_changed("android-unattended-status", status);
            }
            if let Some(executor) = parsed["root_executor"].as_str() {
                set_local_if_changed("android-unattended-root-executor", executor);
            }
            if let Some(available) = parsed["root_available"].as_bool() {
                set_local_if_changed(
                    "android-unattended-root-available",
                    if available { "Y" } else { "N" },
                );
            }
            if let Some(ready) = parsed["accessibility_ready"].as_bool() {
                set_local_if_changed(
                    "android-unattended-accessibility-ready",
                    if ready { "Y" } else { "N" },
                );
            }
            if let Some(ready) = parsed["all_files_access_ready"].as_bool() {
                set_local_if_changed(
                    "android-unattended-all-files-access-ready",
                    if ready { "Y" } else { "N" },
                );
            }
            if let Some(root) = parsed["shared_storage_root"].as_str() {
                set_local_if_changed("android-unattended-shared-storage-root", root);
            }
            if let Some(last_error) = parsed["last_error"].as_str() {
                set_local_if_changed("android-unattended-last-error", last_error);
            }
            if let Some(revision) = parsed["applied_revision"].as_str() {
                if !revision.is_empty() {
                    set_local_if_changed("android-unattended-policy-revision-applied", revision);
                }
            }
        }
        "clients" => return cm::get_clients_state(),
        "messages" => {
            let messages = std::mem::take(&mut *CHAT.lock().unwrap());
            return json!(messages).to_string();
        }
        "stop" => {
            api::main_stop_service();
            CHAT.lock().unwrap().clear();
        }
        "allow" => cm::authorize(id),
        "close" => cm::close(id),
        "chat" => cm::send_chat(id, value),
        "voice" => cm::handle_incoming_voice_call(id, value == "accept"),
        "end-voice" => cm::close_voice_call(id),
        "refresh" => api::main_update_temporary_password(),
        "password" if value.chars().count() >= 8 => {
            if !api::main_set_permanent_password_with_result(value) {
                return String::new();
            }
        }
        "enable-audio" | "enable-file-transfer" | "enable-clipboard"
            if value == "N" || value.is_empty() =>
        {
            if api::main_set_option(action.into(), value.clone()).is_err()
                || Config::get_option(action) != value
            {
                return String::new();
            }
        }
        "permissions" => {
            for (key, mask) in [
                ("screen-capture-ready", 1),
                ("service-running", 1),
                ("accessibility-ready", 2),
                ("all-files-access-ready", 4),
            ] {
                let new = if id & mask == 0 { "N" } else { "Y" };
                let key = format!("android-unattended-{key}");
                if LocalConfig::get_option(&key) != new {
                    LocalConfig::set_option(key, new.into());
                }
            }
            let key = "android-unattended-shared-storage-root";
            if LocalConfig::get_option(key) != value {
                LocalConfig::set_option(key.into(), value);
            }
        }
        _ => return String::new(),
    }
    "ok".into()
}

#[no_mangle]
pub extern "system" fn Java_ffi_FFI_hostCommand(
    mut env: JNIEnv,
    _this: JObject,
    action: JString,
    id: i32,
    value: JString,
) -> jstring {
    let result = (|| -> jni::errors::Result<_> {
        let action: String = env.get_string(&action)?.into();
        let value = env.get_string(&value)?.into();
        Ok(env.new_string(command(&action, id, value))?.into_raw())
    })();
    result.unwrap_or_else(|e| {
        hbb_common::log::warn!("Native host JNI failure: {e}");
        std::ptr::null_mut()
    })
}

#[cfg(test)]
mod tests {
    use super::resolve_unattended_heartbeat;

    #[test]
    fn heartbeat_reports_disabled_when_unattended_off() {
        let (status, err) = resolve_unattended_heartbeat(
            false, false, false, "success", "", false, false, false, false,
        );
        assert_eq!(status, "disabled");
        assert!(err.is_empty());
    }

    #[test]
    fn heartbeat_reports_success_when_root_unattended_ready() {
        let (status, err) = resolve_unattended_heartbeat(
            true, true, true, "success", "", true, true, true, true,
        );
        assert_eq!(status, "success");
        assert!(err.is_empty());
    }

    #[test]
    fn heartbeat_reports_pending_user_action_without_root() {
        let (status, err) = resolve_unattended_heartbeat(
            true,
            false,
            false,
            "pending_user_action",
            "root_unavailable",
            false,
            false,
            false,
            false,
        );
        assert_eq!(status, "pending_user_action");
        assert_eq!(err, "root_unavailable");
    }

    #[test]
    fn heartbeat_reports_partial_when_root_ready_but_accessibility_pending() {
        let (status, err) = resolve_unattended_heartbeat(
            true, true, true, "success", "", true, true, false, true,
        );
        assert_eq!(status, "partial");
        assert_eq!(err, "accessibility_enable_failed");
    }
}
