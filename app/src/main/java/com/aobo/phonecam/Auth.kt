package com.aobo.phonecam

import java.security.MessageDigest
import kotlin.random.Random

/** Runtime credentials; enabled only when both fields are non-empty. */
object Auth {
    @Volatile
    var username: String = ""

    @Volatile
    var password: String = ""

    val enabled: Boolean get() = username.isNotEmpty() && password.isNotEmpty()
}

/** HTTP/RTSP Digest helper (RFC 2617, qop optional). */
object Digest {
    private const val REALM = "PhoneCam"

    fun newNonce(): String = "%08x%08x".format(Random.nextInt(), Random.nextInt())

    fun challenge(nonce: String): String = "Digest realm=\"$REALM\", nonce=\"$nonce\""

    fun md5(text: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append("%02x".format(b))
        return sb.toString()
    }

    fun verify(method: String, uri: String, authorization: String?, nonce: String): Boolean {
        if (!Auth.enabled) return true
        if (authorization == null || !authorization.startsWith("Digest ", ignoreCase = true)) return false
        val params = Regex("(\\w+)=(?:\"([^\"]*)\"|([^,\\s]+))").findAll(authorization.substring(7))
            .associate { it.groupValues[1].lowercase() to it.groupValues[2].ifEmpty { it.groupValues[3] } }
        if (params["username"] != Auth.username) return false
        val response = params["response"] ?: return false
        val digestUri = params["uri"] ?: uri
        val ha1 = md5("${Auth.username}:$REALM:${Auth.password}")
        val ha2 = md5("$method:$digestUri")
        val expected = if (params["qop"] != null) {
            md5("$ha1:$nonce:${params["nc"]}:${params["cnonce"]}:${params["qop"]}:$ha2")
        } else {
            md5("$ha1:$nonce:$ha2")
        }
        return expected.equals(response, ignoreCase = true)
    }
}
