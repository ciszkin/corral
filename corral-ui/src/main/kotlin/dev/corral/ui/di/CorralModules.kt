package dev.corral.ui.di

import dev.corral.ui.CorralApi
import dev.corral.ui.app.AppViewModel
import dev.corral.ui.app.Role
import dev.corral.ui.config.ConfigViewModel
import dev.corral.ui.data.ClientLinkSource
import dev.corral.ui.data.ClientRecord
import dev.corral.ui.data.ClientRecordWriter
import dev.corral.ui.data.CliDoctorClientLinkSource
import dev.corral.ui.data.LinkResolver
import dev.corral.ui.data.LinkSource
import dev.corral.ui.data.PROBE_TIMEOUT_MS
import dev.corral.ui.data.Prefs
import dev.corral.ui.data.ProbeOutcome
import dev.corral.ui.data.RecordFact
import dev.corral.ui.data.UiPrefs
import dev.corral.ui.data.probeDaemon
import dev.corral.ui.data.recordPath
import dev.corral.ui.data.tcpConnect
import dev.corral.ui.pool.PoolViewModel
import kotlinx.coroutines.CoroutineScope
import org.koin.dsl.module

object CorralModules {
    fun dataModule(scope: CoroutineScope, prefs: Prefs, prefsStore: UiPrefs) = module {
        single { scope }
        single { prefs }
        single { prefsStore }
    }

    fun vmModule(
        apiFactory: (url: String, owner: String, token: String) -> CorralApi,
        initialUrl: String,
        initialOwner: String,
        initialSource: LinkSource,
        /** The local `CORRAL_UI_ROLE` override, resolved by the entry point; null when unset. */
        roleOverride: Role? = null,
        record: ClientRecordWriter = ClientRecord(),
        env: Map<String, String> = System.getenv(),
        probeTimeoutMs: Long = PROBE_TIMEOUT_MS,
        socketConnect: (String, Int, Int) -> Boolean = ::tcpConnect,
        clientLinkSource: ClientLinkSource? = CliDoctorClientLinkSource(),
        daemonLinkProbe: (suspend (CorralApi) -> ProbeOutcome)? = { probeDaemon(it, probeTimeoutMs) },
        recordFact: () -> RecordFact = { LinkResolver.readRecord(recordPath()) },
        /** The access-file rule token for a local console; empty on a machine without one. */
        initialToken: String = "",
    ) = module {
        single {
            AppViewModel(
                apiFactory, get(), get(), initialUrl, initialOwner, initialSource, get(),
                System::currentTimeMillis, roleOverride, record, env, probeTimeoutMs, socketConnect,
                initialToken,
            )
        }
        single {
            val app = get<AppViewModel>()
            PoolViewModel(
                { app.currentApi() }, app, get(),
                clientLinkSource = clientLinkSource,
                daemonLinkProbe = daemonLinkProbe,
                recordFact = recordFact,
                clock = System::currentTimeMillis,
            )
        }
        single {
            val app = get<AppViewModel>()
            ConfigViewModel({ app.currentApi() }, app, get())
        }
    }
}
