package dev.chuckest.benchmark

import okhttp3.OkHttpClient

class ClientHandle(val client: OkHttpClient, val close: () -> Unit)
