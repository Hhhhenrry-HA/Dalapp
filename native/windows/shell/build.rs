fn main() {
    let product: serde_json::Value =
        serde_json::from_str(include_str!("tauri.conf.json")).expect("product");
    let code = product["bundle"]["windows"]["wix"]["upgradeCode"]
        .as_str()
        .expect("upgrade code");
    println!("cargo:rustc-env=DALAPP_UPGRADE={code}");
    tauri_build::build()
}
