package viaduct.engine.runtime2.resolution.framework

import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.hasOutputValue

/** Source-owned argumentless fields suppress their standard resolver and its input demand. */
internal fun EngineObjectData.Sync.requiresStandardResolution(key: ObjectEngineResult.ObjectKey): Boolean = key.field.args.isNotEmpty() || !hasOutputValue(key.field.name)
