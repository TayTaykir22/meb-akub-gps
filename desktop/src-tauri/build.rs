// Firebase client configuration only. Never read a service account or embed the full file.
#[cfg(feature = "desktop")]
fn configure_firebase() {
    const FILE: &str = "../../app/google-services.json";
    println!("cargo:rerun-if-changed={FILE}");
    let from_env = std::env::var("AKUB_FIREBASE_API_KEY").ok()
        .map(|s| s.trim().to_owned()).filter(|s| !s.is_empty());
    let key = from_env.or_else(|| {
        let data = std::fs::read(FILE).ok()?;
        let config: serde_json::Value = serde_json::from_slice(&data).expect("Invalid Android Firebase JSON");
        assert!(config["project_info"]["project_id"] == "meb-akub-gps", "Unexpected Firebase project");
        let client = config["client"].as_array()?.iter()
            .find(|c| c["client_info"]["android_client_info"]["package_name"] == "tr.akub.field")?;
        client["api_key"][0]["current_key"].as_str().map(String::from)
    });
    if let Some(key) = key {
        assert!(key.starts_with("AIza") && key.len()==39 && key.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b,b'-'|b'_')), "Invalid Firebase client key");
        println!("cargo:rustc-env=AKUB_BUNDLED_FIREBASE_KEY={key}");
    } else if std::env::var("PROFILE").as_deref()==Ok("release") {
        panic!("Firebase client configuration missing. Provide app/google-services.json or AKUB_FIREBASE_API_KEY before packaging.");
    }
}

fn main() {
    println!("cargo:rerun-if-env-changed=AKUB_FIREBASE_API_KEY");
    #[cfg(feature = "desktop")]
    configure_firebase();
    println!("cargo:rerun-if-changed=proto/mesh.proto");
    prost_build::Config::new()
        .protoc_executable(protoc_bin_vendored::protoc_bin_path().unwrap())
        .compile_protos(&["proto/mesh.proto"], &["proto"])
        .unwrap();
    #[cfg(feature = "desktop")]
    tauri_build::build()
}
