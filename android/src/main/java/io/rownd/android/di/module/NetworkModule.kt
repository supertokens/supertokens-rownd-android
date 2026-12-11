package io.rownd.android.di.module

import com.supertokens.session.SuperTokensInterceptor
import dagger.Module
import dagger.Provides
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.rownd.android.util.ReconnectSessionGuard
import io.rownd.android.util.RowndContext
import io.rownd.android.util.SuperTokensSessionBridge

@Module
class NetworkModule {
    @Provides fun provideHttpClientEngine(rowndContext: RowndContext): HttpClientEngine {
        return OkHttp.create {
            addInterceptor(SuperTokensInterceptor())
            addInterceptor(ReconnectSessionGuard {
                rowndContext.config.applicationContext?.let(SuperTokensSessionBridge::storedAccessToken)
            })
        }
    }
}
