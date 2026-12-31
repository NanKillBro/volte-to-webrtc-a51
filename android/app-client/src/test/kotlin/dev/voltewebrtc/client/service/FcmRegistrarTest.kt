package dev.voltewebrtc.client.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class FcmRegistrarTest {
    @Test
    fun parsesGoogleServicesJsonForClientPackage() {
        val sample = """
            {
              "project_info": {
                "project_number": "1234567890",
                "project_id": "blowunlock-shared-proj"
              },
              "client": [
                {
                  "client_info": {
                    "mobilesdk_app_id": "1:1234567890:android:aaa",
                    "android_client_info": {"package_name": "dev.blowunlock.app"}
                  },
                  "api_key": [{"current_key": "key-blowunlock"}]
                },
                {
                  "client_info": {
                    "mobilesdk_app_id": "1:1234567890:android:bbb",
                    "android_client_info": {"package_name": "dev.voltewebrtc.client"}
                  },
                  "api_key": [{"current_key": "key-volte-client"}]
                }
              ]
            }
        """.trimIndent()

        val parsed = FcmRegistrar.parseGoogleServicesJson(sample, "dev.voltewebrtc.client")
        assertEquals("blowunlock-shared-proj", parsed.projectId)
        assertEquals("1234567890", parsed.projectNumber)
        assertEquals("1:1234567890:android:bbb", parsed.applicationId)
        assertEquals("key-volte-client", parsed.apiKey)
    }
}
