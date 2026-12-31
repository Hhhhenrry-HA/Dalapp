fn main() {
    let product: serde_json::Value =
        serde_json::from_str(include_str!("tauri.conf.json")).expect("product");
    println!("cargo:rerun-if-env-changed=TAURI_CONFIG");
    let configured: serde_json::Value = std::env::var("TAURI_CONFIG")
        .map(|s| serde_json::from_str(&s).expect("packaging configuration"))
        .unwrap_or_default();
    let code = configured["bundle"]["windows"]["wix"]["upgradeCode"]
        .as_str()
        .or_else(|| product["bundle"]["windows"]["wix"]["upgradeCode"].as_str())
        .expect("upgrade code");
    println!("cargo:rustc-env=DALAPP_UPGRADE={code}");
    tauri_build::build()
}
