package io.rownd.android

import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class HubLoaderConfigInstrumentedTest {
    private val fixture = EmailChangeReproFixture()

    @Before
    fun setUp() = fixture.setUp()

    @After
    fun tearDown() = fixture.tearDown()

    @Test
    fun mobileAppConfigAdvertisesCompactLinks() {
        val process = fixture.launch()
        process.awaitStartup()

        val url = runBlocking { process.client.config.hubLoaderUrl(restoreSession = false) }.toUri()
        val config = JSONObject(String(Base64.getDecoder().decode(url.getQueryParameter("config"))))

        assertEquals("/mobile_app", url.path)
        assertEquals(listOf("compact"), config.getJSONArray("linkCapabilities").let { caps ->
            List(caps.length()) { caps.getString(it) }
        })
        assertEquals(process.client.config.appKey, config.getString("appKey"))
    }
}
