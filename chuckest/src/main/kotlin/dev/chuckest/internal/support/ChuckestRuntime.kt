package dev.chuckest.internal.support

import dev.chuckest.api.ChuckestCollector

/**
 * Process-wide registry of the most recently constructed [ChuckestCollector]
 *.
 *
 * The public API keeps collectors instance-based: the app
 * constructs one and hands it to [dev.chuckest.api.ChuckestInterceptor].
 * The inspector screens live inside this library and must observe the
 * invalidations of exactly the instance the interceptor writes through, so
 * each collector registers itself on construction.
 *
 * Registration is an identity record only — it performs no capture work,
 * creates no threads or storage, and therefore does not violate the
 * "no capture side effects at construction" contract. The most recent
 * registration wins, which matches single-collector host apps and keeps
 * instrumentation tests isolated.
 */
internal object ChuckestRuntime {

    @Volatile
    var collector: ChuckestCollector? = null
        private set

    fun register(collector: ChuckestCollector) {
        this.collector = collector
    }
}
