pub fn translate_app_text(key: &str, text: String) -> String {
    match option_env!("RUD_ANDROID_APP_NAME") {
        Some(name) => replace_app_name(key, text, name),
        None => text,
    }
}

fn replace_app_name(key: &str, text: String, app_name: &str) -> String {
    if key == "powered_by_me"
        || key.starts_with("upgrade_rustdesk_server")
        || key == "server-oss-not-support-tip"
    {
        return text;
    }
    text.replace("RustDesk", app_name)
        .replace("Rustdesk", app_name)
}

#[cfg(test)]
mod tests {
    use super::replace_app_name;

    #[test]
    fn app_labels_and_permission_instructions_use_configured_name() {
        for (key, text, expected) in [
            ("About RustDesk", "About RustDesk", "About Example"),
            ("Show RustDesk", "显示 RustDesk", "显示 Example"),
            (
                "android_input_permission_tip2",
                "Turn on [RustDesk Input] service.",
                "Turn on [Example Input] service.",
            ),
            (
                "android_input_permission_tip1",
                "允许 RustDesk 使用无障碍服务。",
                "允许 Example 使用无障碍服务。",
            ),
            (
                "Keep RustDesk background service",
                "保持 RustDesk 后台服务",
                "保持 Example 后台服务",
            ),
            (
                "connecting_status",
                "Connecting to the RustDesk network...",
                "Connecting to the Example network...",
            ),
        ] {
            assert_eq!(replace_app_name(key, text.to_owned(), "Example"), expected);
        }
    }

    #[test]
    fn upstream_attribution_and_server_product_names_are_preserved() {
        for (key, text) in [
            ("powered_by_me", "Powered by RustDesk"),
            (
                "upgrade_rustdesk_server_pro_to_{}_tip",
                "Please upgrade RustDesk Server Pro to {}!",
            ),
            (
                "server-oss-not-support-tip",
                "RustDesk server OSS doesn't include this feature.",
            ),
            ("website", "https://rustdesk.com/"),
        ] {
            assert_eq!(replace_app_name(key, text.to_owned(), "Example"), text);
        }
    }
}
