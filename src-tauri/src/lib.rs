use tauri::{WebviewUrl, WebviewWindowBuilder};

/// User-agent de navegador desktop. O Teams web recusa navegadores móveis
/// ("baixe o app"), e o Outlook web oferece mais recursos nesse modo.
const DESKTOP_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 \
(KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0";

/// Origem da tela inicial local (o lançador). No Android e no Windows o Tauri
/// serve os arquivos em http://tauri.localhost; no Linux/macOS em tauri://localhost.
const HOME_URL: &str = if cfg!(any(windows, target_os = "android")) {
    "http://tauri.localhost/"
} else {
    "tauri://localhost/"
};

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_opener::init())
        .setup(|app| {
            let script = include_str!("inject.js").replace("__HOME_URL__", HOME_URL);

            let builder = WebviewWindowBuilder::new(app, "main", WebviewUrl::App("index.html".into()))
                .title("WorkHub")
                .user_agent(DESKTOP_UA)
                .initialization_script(script);

            #[cfg(desktop)]
            let builder = builder.inner_size(420.0, 860.0);

            builder.build()?;
            Ok(())
        })
        .run(tauri::generate_context!())
        .expect("erro ao iniciar o WorkHub");
}
