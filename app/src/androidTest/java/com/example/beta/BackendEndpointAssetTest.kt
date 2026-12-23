package com.example.beta

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackendEndpointAssetTest {
    @Test
    fun installedAssetIsTheExactEndpointUsedAtRuntimeWithoutBuildConfigFallback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val installed = context.assets.open(BackendEndpointConfig.ASSET_NAME).use(BackendEndpointConfig::read)
        assertEquals(installed.baseUrl, AppConfig.backendBaseUrl)

        val alternateEndpointFields = BuildConfig::class.java.declaredFields.map { it.name }
            .filter { fieldName ->
                fieldName.contains("BACKEND", ignoreCase = true) &&
                    (fieldName.contains("URL", ignoreCase = true) ||
                        fieldName.contains("ENDPOINT", ignoreCase = true))
            }
        assertTrue("endpoint must not have a second BuildConfig source: $alternateEndpointFields",
            alternateEndpointFields.isEmpty())
    }
}
