package dev.voltewebrtc.gateway.root

import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method

/**
 * Executed under root via `su` + `app_process /system/bin dev.voltewebrtc.gateway.root.AudioParamDaemon`.
 * Keeps a single JVM/Binder process alive for <2ms `g_call_forwarding_enable` toggles and resets
 * the HAL parameter back to `false` automatically if the gateway app crashes and closes stdin.
 */
object AudioParamDaemon {
    private const val PARAM_ENABLE = "g_call_forwarding_enable=true"
    private const val PARAM_DISABLE = "g_call_forwarding_enable=false"

    @JvmStatic
    fun main(args: Array<String>) {
        val setParams = resolveSetParameters()
        if (setParams == null) {
            println("ERR:AudioSystem.setParameters_unavailable")
            System.out.flush()
            return
        }

        var enabled = false
        println("READY")
        System.out.flush()

        try {
            val reader = BufferedReader(InputStreamReader(System.`in`))
            while (true) {
                val line = reader.readLine() ?: break
                when (line.trim().uppercase()) {
                    "PING" -> {
                        println("PONG")
                    }
                    "ENABLE" -> {
                        val rc = invokeSetParameters(setParams, PARAM_ENABLE)
                        if (rc == 0) {
                            enabled = true
                            println("OK")
                        } else {
                            println("ERR:rc=$rc")
                        }
                    }
                    "DISABLE" -> {
                        val rc = invokeSetParameters(setParams, PARAM_DISABLE)
                        enabled = false
                        if (rc == 0) {
                            println("OK")
                        } else {
                            println("ERR:rc=$rc")
                        }
                    }
                    "QUIT" -> {
                        println("BYE")
                        System.out.flush()
                        break
                    }
                    else -> {
                        println("ERR:unknown_cmd")
                    }
                }
                System.out.flush()
            }
        } finally {
            // Crash-safety guard: always release call_forwarding_primary if parent dies mid-call.
            if (enabled) {
                runCatching { invokeSetParameters(setParams, PARAM_DISABLE) }
            }
        }
    }

    private fun resolveSetParameters(): Method? {
        return runCatching {
            val cls = Class.forName("android.media.AudioSystem")
            cls.getMethod("setParameters", String::class.java)
        }.getOrNull()
    }

    private fun invokeSetParameters(method: Method, kv: String): Int {
        return runCatching {
            (method.invoke(null, kv) as? Int) ?: 0
        }.getOrElse { -1 }
    }
}
