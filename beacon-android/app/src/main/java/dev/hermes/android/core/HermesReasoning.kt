package dev.hermes.android.core

internal const val PersistentReasoningEffort = "persistent"

/** Hermes' effort ladder, weakest first (agent/reasoning_effort.py EFFORT_LADDER). */
internal val HermesReasoningLevels = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", PersistentReasoningEffort)
