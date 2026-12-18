package com.homeruntech.boundary.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundaryFailureTest {
    @Test
    fun apiErrorOnStderr() {
        assertSame(
            BoundaryFailure.PermissionDenied,
            classify(CliOutput(2, "", "Example diagnostic before the response\r\n \t${apiError("PermissionDenied")}")),
        )
    }

    @Test
    fun noTokenOnStderrMeansSignedOut() {
        assertSame(BoundaryFailure.SignedOut, classify(CliOutput(2, apiError("PermissionDenied"), NO_TOKEN)))
    }

    @Test
    fun linuxKeyringVariants() {
        val warning =
            "Token must be provided via BOUNDARY_TOKEN env var or -token flag. Reading the token can also be disabled via -keyring-type=none."
        val missingEntry =
            "$warning\nbase.ReadTokenFromKeyring: failed to get token from keyring: The specified item could not be found in the keyring"
        val failedToOpen =
            "$warning\nbase.ReadTokenFromKeyring: failed to open keyring: Specified keyring backend not available"

        assertTrue(hasNoTokenDiagnostic(missingEntry))
        assertSame(BoundaryFailure.SignedOut, classify(CliOutput(2, apiError("PermissionDenied"), missingEntry)))
        assertFalse(hasNoTokenDiagnostic(failedToOpen))
        assertSame(BoundaryFailure.NoCredentialStore, classify(CliOutput(2, apiError("PermissionDenied"), failedToOpen)))
        for (keyring in listOf("pass", "secret-service")) {
            val unavailable =
                """Keyring type "$keyring" is not available on this machine. For help with setting up keyrings, see https://www.boundaryproject.io/docs/api-clients/cli."""
            assertFalse(hasNoTokenDiagnostic(unavailable))
            assertSame(BoundaryFailure.NoCredentialStore, classify(CliOutput(2, "", unavailable)))
            // DiscoverKeyringTokenInfo errors are also rendered as JSON CLI errors.
            val jsonError = """{"error":"Error creating API client: ${unavailable.replace("\"", "\\\"")}"}"""
            assertSame(BoundaryFailure.NoCredentialStore, classify(CliOutput(2, "", jsonError)))
        }
    }

    @Test
    fun signedOutDiagnosticWithSuccess() {
        val output = CliOutput(0, """{"status_code":200,"items":[]}""", NO_TOKEN)

        assertNull(classify(output))
        assertTrue(hasNoTokenDiagnostic(output.stderr))
    }

    @Test
    fun unauthenticatedMeansSignedOut() {
        assertSame(BoundaryFailure.SignedOut, classify(CliOutput(2, apiError("Unauthenticated", 401), "")))
    }

    @Test
    fun permissionDeniedWithTokenIsPermissionDenied() {
        val response = """{"status_code":403,"api_error":{"kind":"PermissionDenied","message":"no token found"}}"""

        assertSame(BoundaryFailure.PermissionDenied, classify(CliOutput(2, response, "Unrelated diagnostic")))
        assertSame(BoundaryFailure.PermissionDenied, classify(CliOutput(2, "", response)))
    }

    @Test
    fun notFound() {
        assertSame(BoundaryFailure.TargetNotFound, classify(CliOutput(2, apiError("NotFound", 404), "")))
    }

    @Test
    fun failedPreconditionIsNoWorker() {
        assertSame(BoundaryFailure.NoWorker, classify(CliOutput(2, apiError("FailedPrecondition", 400), "")))
    }

    @Test
    fun knownOtherKindIsNamed() {
        for (kind in listOf("InvalidArgument", "Internal", "invalid list token")) {
            val failure = classify(CliOutput(2, apiError(kind, 400), "")) as BoundaryFailure.OtherApiRefusal

            assertEquals(kind, failure.kind)
            assertTrue(failure.message().contains("($kind)"))
        }
    }

    @Test
    fun unknownKindIsNotNamed() {
        val kind = "Arbitrary $SENTINEL"
        val failure = classify(CliOutput(2, apiError(kind), "")) as BoundaryFailure.OtherApiRefusal

        assertNull(failure.kind)
        assertNull(BoundaryFailure.OtherApiRefusal(kind).kind)
        assertFalse(failure.message().contains(SENTINEL))
        assertFalse(failure.toString().contains(SENTINEL))
    }

    @Test
    fun clientErrorHidesText() {
        val failure = classify(
            CliOutput(2, "", """{"error":"dial tcp 192.0.2.1:9200: connect: $SENTINEL"}"""),
        )

        assertSame(BoundaryFailure.ControllerUnreachable, failure)
        assertFalse(failure!!.message().contains(SENTINEL))
    }

    @Test
    fun unreachableControllerBeatsNoTokenLines() {
        // A signed-out client with no network: the network repair must come first, sign-in cannot work yet.
        val stderr = "$NO_TOKEN\n" + """{"error":"dial tcp: lookup controller.example: no such host"}"""
        assertSame(BoundaryFailure.ControllerUnreachable, classify(CliOutput(2, "", stderr)))
    }

    @Test
    fun garbageIsUnreadable() {
        for (stdout in listOf(SENTINEL, """{"unrelated":"$SENTINEL"}""", """{"api_error":"$SENTINEL"}""")) {
            val failure = classify(CliOutput(2, stdout, "")) as BoundaryFailure.Unreadable

            assertEquals(ResponsePart.ERROR, failure.part)
            assertFalse(failure.message().contains(SENTINEL))
        }
    }

    @Test
    fun everyFailureNamesItsRepair() {
        val cases = listOf(
            BoundaryFailure.SignedOut to
                "You are not signed in to Boundary. Sign in from the Boundary tool window, then connect again.",
            BoundaryFailure.PermissionDenied to
                "Your Boundary user may not use this target. Ask for access to it, then connect again.",
            BoundaryFailure.TargetNotFound to
                "Boundary does not know this target. Check the target in the data source, or pick it again in the Boundary tool window.",
            BoundaryFailure.NoWorker to
                "Boundary cannot serve this target right now (for example, no worker is available). Try again in a few minutes.",
            BoundaryFailure.OtherApiRefusal("Internal") to
                "Boundary refused the request (Internal). Ask your Boundary administrator, with the time of this message.",
            BoundaryFailure.OtherApiRefusal(null) to
                "Boundary refused the request (unknown reason). Ask your Boundary administrator, with the time of this message.",
            BoundaryFailure.ControllerUnreachable to
                "The Boundary controller cannot be reached. Check your network or VPN and the controller address in Settings | Tools | Boundary.",
            BoundaryFailure.Unreadable(ResponsePart.PROXY_STARTUP) to
                "The Boundary client returned a response the plugin cannot read (proxy startup). Update the Boundary client, or report this with your client version.",
            BoundaryFailure.ClientMissing to
                "No Boundary client was found. Install the Boundary CLI or Boundary Desktop, or choose the boundary executable in Settings | Tools | Boundary.",
            BoundaryFailure.ClientTooOld("0.18.0", "0.19.5") to
                "The Boundary client is version 0.18.0; the plugin needs 0.19.5 or later. Update it, or choose another boundary executable in Settings | Tools | Boundary.",
            BoundaryFailure.NoController to
                "No Boundary controller address is set. Enter it in Settings | Tools | Boundary, or set BOUNDARY_ADDR before starting the IDE.",
            BoundaryFailure.UnsupportedEnvironment to
                "Boundary connections are not supported in Remote Development yet. Use the IDE on your own machine for this data source.",
            BoundaryFailure.UnsupportedDriver("selected") to
                "The selected driver is not supported with Boundary. Change the data source's driver to Microsoft SQL Server.",
            BoundaryFailure.FixedPortInUse(14333) to
                "Local port 14333 is already in use. Choose another local port for this data source, or leave the port empty.",
            BoundaryFailure.ProxyStartTimeout to
                "The Boundary proxy did not start in time. Connect again; if it keeps failing, check the Boundary client in Settings | Tools | Boundary.",
            BoundaryFailure.RetryExhausted to
                "The database refused the connection again with new Boundary credentials. Check that your Boundary user may use this database, then connect again.",
            BoundaryFailure.ConnectionFailed("08001") to
                "The connection through the Boundary proxy failed (SQL state 08001). Connect again; if it keeps failing, check the target with your Boundary administrator.",
            BoundaryFailure.ConnectionFailed(SENTINEL) to
                "The connection through the Boundary proxy failed (SQL state unknown). Connect again; if it keeps failing, check the target with your Boundary administrator.",
            BoundaryFailure.CredentialsInUrl to
                "This data source's URL contains a user name or password. Remove them from the URL, then switch the data source to Boundary.",
            BoundaryFailure.SignInFailed to
                "Sign-in to Boundary did not complete. Try again; if your browser did not open, check the controller address in Settings | Tools | Boundary.",
            BoundaryFailure.NoCredentialStore to
                "The Boundary client cannot store your sign-in, because no credential store is available. Set up one the client supports (on Linux, a Secret Service such as GNOME Keyring, or pass), then sign in again.",
            BoundaryFailure.UnsupportedAuthMethod to
                "Only OIDC sign-in to Boundary is supported. Clear the auth method in Settings | Tools | Boundary, or enter an OIDC auth method.",
            BoundaryFailure.MissingTarget to
                "This data source has no Boundary target. Enter the target id in the data source's Boundary settings, or create the data source from the Boundary tool window.",
            BoundaryFailure.UnsupportedSqlServerSetting("failoverPartner") to
                "This data source sets failoverPartner, which cannot work through a Boundary proxy. Remove it from the data source's URL and driver properties.",
            BoundaryFailure.ControllerMismatch to
                "This data source uses a different Boundary controller than the one in Settings | Tools | Boundary. Change one of them so they match; the plugin signs in to one controller at a time.",
            BoundaryFailure.CancelFailed("s_TEST000001") to
                "The Boundary session s_TEST000001 could not be cancelled. It ends by itself when it expires; you can also run: boundary sessions cancel -id s_TEST000001",
        )

        for ((failure, text) in cases) {
            assertEquals(failure.messageKey, text, failure.message())
        }
        assertNull(BoundaryFailure.ConnectionFailed("a0000").sqlState)
        assertFalse(BoundaryFailure.UnsupportedSqlServerSetting("accessToken=$SENTINEL").message().contains(SENTINEL))
        assertFalse(BoundaryFailure.CancelFailed(SENTINEL).message().contains(SENTINEL))
    }

    private fun apiError(kind: String, status: Int = 403): String =
        """{"context":"Synthetic request","status_code":$status,"api_error":{"kind":"$kind","message":"$SENTINEL"}}"""

    private companion object {
        const val NO_TOKEN = "No saved credential found, continuing without\nno token found"
        const val SENTINEL = "SENTINEL-PASSWORD-7f3a"
    }
}
