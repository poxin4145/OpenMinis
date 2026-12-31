package com.openminis.app.ssh

import com.jcraft.jsch.JSch
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * Regression tests for the Freestyle SSH gateway failure:
 * "Algorithm negotiation fail: server_host_key" because the server
 * offers only ssh-ed25519 and, without BouncyCastle on the classpath,
 * JSch dropped ssh-ed25519 from its proposal on Android.
 */
class SshCryptoTest {

    @Test
    fun `bouncycastle classes JSch needs are loadable`() {
        for (name in SshClient.requiredCryptoClasses) {
            assertNotNull(name, Class.forName(name))
        }
    }

    @Test
    fun `jsch maps ssh-ed25519 to an implementation class`() {
        // On the JVM unit-test runtime JavaVersion may select the jce
        // variant; on Android it selects bc. Either way a class name
        // must be configured and loadable.
        val impl = JSch.getConfig("ssh-ed25519")
        assertTrue(impl.isNotEmpty())
        assertNotNull(Class.forName(impl))
        assertTrue(JSch.getConfig("server_host_key").contains("ssh-ed25519"))
    }

    @Test
    fun `ed25519 sign and verify roundtrip via bouncycastle`() {
        val generator = Ed25519KeyPairGenerator()
        generator.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val pair = generator.generateKeyPair()
        val message = "freestyle host key".toByteArray()

        val signer = Ed25519Signer()
        signer.init(true, pair.private as Ed25519PrivateKeyParameters)
        signer.update(message, 0, message.size)
        val signature = signer.generateSignature()
        assertEquals(64, signature.size)

        val verifier = Ed25519Signer()
        verifier.init(false, pair.public as Ed25519PublicKeyParameters)
        verifier.update(message, 0, message.size)
        assertTrue(verifier.verifySignature(signature))
    }
}
