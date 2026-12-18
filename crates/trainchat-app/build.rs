use std::fs;
use std::path::PathBuf;

fn main() {
    let gradle_file = PathBuf::from("../../android/app/build.gradle.kts");
    println!("cargo:rerun-if-changed={}", gradle_file.display());
    let gradle = fs::read_to_string(&gradle_file)
        .expect("Android Gradle build file must be available to define the product version");
    let version = gradle
        .lines()
        .find_map(|line| {
            let (key, value) = line.trim().split_once('=')?;
            (key.trim() == "versionName").then(|| value.trim().trim_matches('"').to_owned())
        })
        .filter(|value| !value.is_empty())
        .expect("android/app/build.gradle.kts must define a non-empty versionName");
    println!("cargo:rustc-env=TRAINCHAT_APP_VERSION={version}");

    let config = slint_build::CompilerConfiguration::new()
        .with_bundled_translations("ui/i18n")
        .with_default_translation_context(slint_build::DefaultTranslationContext::None);
    slint_build::compile_with_config("ui/app.slint", config).expect("Slint UI should compile");
    println!("cargo:rerun-if-changed=ui");
}
