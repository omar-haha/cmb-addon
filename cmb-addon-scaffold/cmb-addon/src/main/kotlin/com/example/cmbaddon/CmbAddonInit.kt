package com.example.cmbaddon

import com.github.synnerz.devonian.Devonian
import com.github.synnerz.devoniandoogan.features.CustomMobHighlight
import net.fabricmc.api.ClientModInitializer

/**
 * This is the whole trick: devoniandoogan itself registers its features by calling
 * Devonian.addFeatureInstance(...) from its own preInit(). That's a public Devonian API
 * meant for third-party addons to hook into — confirmed by decompiling Devonian.class
 * itself (devonian-1.28.9.jar), whose own onInitializeClient() populates featureInstances
 * this same way. So we don't need to touch or rebuild devoniandoogan's jar at all. We just
 * need our own tiny mod that calls the same public method.
 *
 * NOTE: `Devonian` is a Kotlin `object` (singleton). `INSTANCE` is a synthetic static field
 * the Kotlin compiler generates purely for Java interop — from Kotlin call sites you refer
 * to the object directly (`Devonian.addFeatureInstance(...)`), never `Devonian.INSTANCE.x`.
 *
 * Load order DOES matter here, and it's a hard requirement, not a nice-to-have: Devonian's
 * own onInitializeClient() walks featureInstances exactly once — `for (f in featureInstances)
 * f.preinitialize()`, then later the same loop again for `.initialize()` — so
 * addFeatureInstance() has to run *before* that loop, not just before the game finishes
 * loading. Add it too late (e.g. from some later lifecycle event) and the feature is in the
 * list but nobody ever called preinitialize()/initialize() on it — it silently never turns
 * on. Fabric Loader doesn't formally document entrypoint invocation order as guaranteed, but
 * in practice it resolves entrypoints in the mod dependency graph's order, so declaring
 * "devonian" as a required dependency in fabric.mod.json (already present) is what actually
 * makes Devonian's onInitializeClient run — and therefore populate/consume its feature
 * list — before ours. This is the same shape of registration devoniandoogan itself used
 * against the same Devonian API, which is the real-world existence proof that it holds up.
 */
object CmbAddonInit : ClientModInitializer {
    override fun onInitializeClient() {
        Devonian.addFeatureInstance(CustomMobHighlight)
    }
}
