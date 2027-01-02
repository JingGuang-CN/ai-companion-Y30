package android.content

/** In-memory preferences for exercising production callers without an Android runtime. */
open class Context {
    companion object { const val MODE_PRIVATE = 0 }
    val applicationContext: Context get() = this
    private val preferences = mutableMapOf<String, SharedPreferences>()
    fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        preferences.getOrPut(name) { SharedPreferences() }
}

class SharedPreferences {
    private val values = mutableMapOf<String, Any>()
    fun getString(key: String, default: String?): String? = values[key] as? String ?: default
    fun getInt(key: String, default: Int): Int = values[key] as? Int ?: default
    fun getFloat(key: String, default: Float): Float = values[key] as? Float ?: default
    fun getBoolean(key: String, default: Boolean): Boolean = values[key] as? Boolean ?: default
    fun edit(): Editor = Editor()

    inner class Editor {
        private val pending = mutableMapOf<String, Any?>()
        fun putString(key: String, value: String): Editor = apply { pending[key] = value }
        fun putInt(key: String, value: Int): Editor = apply { pending[key] = value }
        fun putFloat(key: String, value: Float): Editor = apply { pending[key] = value }
        fun putBoolean(key: String, value: Boolean): Editor = apply { pending[key] = value }
        fun remove(key: String): Editor = apply { pending[key] = null }
        fun apply() {
            pending.forEach { (key, value) ->
                if (value == null) values.remove(key) else values[key] = value
            }
        }
    }
}
