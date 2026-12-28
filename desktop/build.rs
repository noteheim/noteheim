#[cfg(not(target_os = "linux"))]
fn main() {
    tauri_build::build()
}

/// Puts the built web app into the program, as a list of (path, content).
#[cfg(target_os = "linux")]
fn main() {
    use std::{env, fs, path::Path};
    fn collect(dir: &Path, root: &Path, list: &mut String) {
        for entry in fs::read_dir(dir).expect("run `npm --prefix ../web run build` first") {
            let path = entry.unwrap().path();
            if path.is_dir() {
                collect(&path, root, list);
            } else if path.extension().is_none_or(|e| e != "gz") {
                let name = path.strip_prefix(root).unwrap().to_str().unwrap();
                list.push_str(&format!("(\"/{name}\", include_bytes!({path:?})),\n"));
            }
        }
    }
    let root = Path::new(&env::var("CARGO_MANIFEST_DIR").unwrap()).join("../web/dist");
    let mut list = String::new();
    collect(&root, &root, &mut list);
    fs::write(Path::new(&env::var("OUT_DIR").unwrap()).join("dist.rs"), format!("&[\n{list}]")).unwrap();
    let package = fs::read_to_string(root.join("../package.json")).unwrap();
    let version = package.split("\"version\": \"").nth(1).and_then(|v| v.split('"').next()).expect("it has a version");
    println!("cargo:rustc-env=NOTEHEIM_VERSION={version}");
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=../web/package.json");
    println!("cargo:rerun-if-changed={}", root.display());
}
