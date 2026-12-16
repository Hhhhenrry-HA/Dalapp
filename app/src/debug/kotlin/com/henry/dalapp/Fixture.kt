package com.henry.dalapp

internal fun fixtureCatalog(root: String): String? =
    if (root == "http://127.0.0.1:47811/") "http://127.0.0.1:47812/catalog.json" else null
