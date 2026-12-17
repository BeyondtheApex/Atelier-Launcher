package dev.flutterlauncher.home

import ai.koog.agents.snapshot.feature.AgentCheckpointData
import ai.koog.agents.snapshot.providers.PersistenceStorageProvider
import ai.koog.agents.snapshot.providers.PersistenceUtils

/** Only the newest complete graph node is needed. Invalidate it before invoking a host tool. */
internal class TurnCheckpoint(private val store: AgentStore, private val session: String, private val turn: String)
    : PersistenceStorageProvider<Unit> {
    private val json = PersistenceUtils.defaultCheckpointJson
    private var latest: AgentCheckpointData? = null

    fun read(): AgentCheckpointData? = store.snapshot(session, turn)?.let {
        json.decodeFromString(AgentCheckpointData.serializer(), it.decodeToString())
    }

    override suspend fun getLatestCheckpoint(sessionId: String, filter: Unit?) = latest
    override suspend fun getCheckpoints(sessionId: String, filter: Unit?) = listOfNotNull(latest)
    override suspend fun saveCheckpoint(sessionId: String, agentCheckpointData: AgentCheckpointData) {
        if (agentCheckpointData.graphProperties == null) return
        val bytes = json.encodeToString(AgentCheckpointData.serializer(), agentCheckpointData).encodeToByteArray()
        store.snapshot(session, turn, bytes.takeIf { it.size <= 768 * 1024 })
        latest = agentCheckpointData
    }
}
