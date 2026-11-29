package com.example.sol

import android.app.Application
import android.content.ComponentCallbacks2
import com.example.sol.core.Assistant
import com.example.sol.core.Phone
import com.example.sol.core.Prefs
import com.example.sol.core.Reminders
import com.example.sol.llm.Llm
import com.example.sol.models.ModelStore
import com.example.sol.voice.SpeechInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Manual DI: one small object graph, created lazily — no Hilt/Koin/reflection at startup. */
class Graph(app: Application) {
    val prefs = Prefs(app)
    val models = ModelStore(app, prefs)
    val reminders = Reminders(app, prefs)
    val llm = Llm(app.cacheDir)
    val assistant = Assistant(prefs, models, Phone(app), reminders, SpeechInput(app.assets), llm)
}

class SolApp : Application() {
    val graph by lazy { Graph(this) }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Android is short on RAM or Sol has been in the background a while: drop native models
        // (speech models reload in ~1 s, the LLM in a few seconds). A quick app switch keeps them.
        val lowRam = level in ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW..ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (lowRam || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            graph.assistant.releaseEngines()
            CoroutineScope(Dispatchers.Default).launch { graph.llm.unload() }
        }
    }
}
