fn main() {
    let config = slint_build::CompilerConfiguration::new()
        .with_bundled_translations("ui/i18n")
        .with_default_translation_context(slint_build::DefaultTranslationContext::None);
    slint_build::compile_with_config("ui/app.slint", config).expect("Slint UI should compile");
    println!("cargo:rerun-if-changed=ui");
}
