package io.github.ccch1mneyyy.dsh_app

import io.github.ccch1mneyyy.dsh_app.diagnostics.SystemImeEvidence
import io.github.ccch1mneyyy.dsh_app.phone.SafetyRules
import io.github.ccch1mneyyy.dsh_app.phone.background.Proto
import io.github.ccch1mneyyy.dsh_app.phone.background.ProbeActivityContract
import io.github.ccch1mneyyy.dsh_app.update.privileged.SelfUpdatePolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class HostPackageIdentityTest {
    @Test
    fun privilegedHelpersAndSafetyChecksUseTheInstalledHostIdentity() {
        val expected = BuildConfig.HOST_APPLICATION_ID
        assertEquals(expected, SystemImeEvidence.APP_PACKAGE)
        assertEquals(expected, SafetyRules.OWN_PACKAGE)
        assertEquals(expected, Proto.APP_PACKAGE)
        assertEquals(expected, ProbeActivityContract.PACKAGE)
        assertEquals(expected, SelfUpdatePolicy.PACKAGE)
    }

    @Test
    fun probeComponentKeepsItsImplementationClassInTheLibraryNamespace() {
        assertEquals("io.github.ccch1mneyyy.dsh_app.phone.background.BackgroundProbeActivity",
            ProbeActivityContract.ACTIVITY)
    }
}
