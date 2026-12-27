package dev.trainchat.data

import android.content.SharedPreferences

/** KTX edit(commit = true) discards the result needed by durable writes. */
internal inline fun SharedPreferences.commitChanges(update: SharedPreferences.Editor.() -> Unit): Boolean {
    //noinspection UseKtx
    val editor = edit()
    editor.update()
    return editor.commit()
}
