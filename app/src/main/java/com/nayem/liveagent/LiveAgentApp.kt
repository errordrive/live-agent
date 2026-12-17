package com.nayem.liveagent

import android.app.Application
import com.nayem.liveagent.agent.AgentOrchestrator
import com.nayem.liveagent.agent.TaskEngine
import com.nayem.liveagent.data.AppStores
import com.nayem.liveagent.data.SecureStore

class LiveAgentApp : Application() {

    companion object {
        lateinit var stores: AppStores
        lateinit var secure: SecureStore
        lateinit var orchestrator: AgentOrchestrator

        /** Worker Agent queue (v1.3.0): enqueue fast, answer later. */
        lateinit var taskEngine: TaskEngine
    }

    override fun onCreate() {
        super.onCreate()
        stores = AppStores(this)
        secure = SecureStore(this)
        orchestrator = AgentOrchestrator(this, stores, secure)
        taskEngine = TaskEngine(this, orchestrator)
    }
}
