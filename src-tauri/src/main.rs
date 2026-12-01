// Prevents an additional console window on Windows in release builds.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    // Reading a PDF's text for search runs in a helper process (see attach_index.rs).
    #[cfg(not(target_os = "android"))]
    if let Some(arg) = std::env::args().nth(1)
        && (arg == tern_app::PDF_HELPER_ARG || arg == tern_app::PDF_FLATTEN_ARG)
    {
        tern_app::pdf_helper(&arg);
    }
    // An AI app talking to Tern (MCP; see mcp/bridge.rs).
    #[cfg(not(target_os = "android"))]
    if std::env::args().nth(1).as_deref() == Some(tern_app::MCP_ARG) {
        tern_app::mcp_bridge();
    }
    tern_app::run();
}
