use std::env;
use std::fs;
use std::path::PathBuf;

fn main() {
    println!("cargo:rerun-if-changed=csrc/ort_embed_shim.c");
    println!("cargo:rerun-if-changed=third_party/onnxruntime_c_api.h");
    println!("cargo:rerun-if-changed=third_party/onnxruntime_error_code.h");
    println!("cargo:rerun-if-changed=third_party/onnxruntime_ep_c_api.h");
    println!("cargo:rerun-if-changed=build.rs");

    let mut build = cc::Build::new();
    build
        .file("csrc/ort_embed_shim.c")
        .include("third_party")
        .flag_if_supported("-std=c11")
        .flag_if_supported("-fvisibility=hidden")
        .flag_if_supported("-Wall")
        .flag_if_supported("-Wextra")
        .compile("ort_embed_shim");

    println!("cargo:rustc-link-lib=dl");

    let out_dir = PathBuf::from(env::var("OUT_DIR").expect("OUT_DIR is set"));
    let map_path = out_dir.join("abel_embed_jni.exports.map");
    let exports = [
        "Java_org_mobileagent_v2_app_rag_JniOrtEmbedderNativeApi_nativeProbeOrtRuntime",
        "Java_org_mobileagent_v2_app_rag_JniOrtEmbedderNativeApi_nativeCreateSession",
        "Java_org_mobileagent_v2_app_rag_JniOrtEmbedderNativeApi_nativeEmbed",
        "Java_org_mobileagent_v2_app_rag_JniOrtEmbedderNativeApi_nativeCloseSession",
    ];
    let mut map = String::from("{\n  global:\n");
    for symbol in exports {
        map.push_str("    ");
        map.push_str(symbol);
        map.push_str(";\n");
    }
    map.push_str("  local: *;\n};\n");
    fs::write(&map_path, map).expect("write export version script");
    println!(
        "cargo:rustc-cdylib-link-arg=-Wl,--version-script={}",
        map_path.display()
    );
    println!("cargo:rustc-cdylib-link-arg=-Wl,--exclude-libs,ALL");
}
