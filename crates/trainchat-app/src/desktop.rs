fn main() {
    if let Err(_error) = trainchat_app::run_desktop() {
        eprintln!("TrainChat: ошибка запуска приложения");
        std::process::exit(1);
    }
}
