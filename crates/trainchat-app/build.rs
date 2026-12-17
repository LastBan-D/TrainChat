fn main() {
    slint_build::compile("ui/app.slint").expect("Slint UI should compile");
    println!("cargo:rerun-if-changed=ui");
}
