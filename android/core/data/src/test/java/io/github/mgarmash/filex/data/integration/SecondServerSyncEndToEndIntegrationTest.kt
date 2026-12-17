package io.github.mgarmash.filex.data.integration

/** Runs the ADR-0004 end-to-end matrix against the second independent disposable server. */
class SecondServerSyncEndToEndIntegrationTest : SyncEndToEndIntegrationTest() {
    override fun serverEnvPrefix(): String = "FILEX_IT2"
}
