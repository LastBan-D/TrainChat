package dev.trainchat

import android.app.Application
import dev.trainchat.di.AppGraph

/** Инициализирует единственный composition root для Activity и receivers. */
class TrainChatApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppGraph.init(this)
    }
}
