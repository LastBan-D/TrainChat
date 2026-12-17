fn main() {
    if let Err(error) = trainchat_app::run_desktop() {
        eprintln!("TrainChat: ошибка запуска: {error}");
        std::process::exit(1);
    }
}
