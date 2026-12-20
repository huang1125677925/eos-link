package com.eoslink.app

import android.app.Application
import com.eoslink.app.data.CameraRepository
import com.eoslink.app.data.ThumbnailLoader

class EosLinkApp : Application() {

    lateinit var repository: CameraRepository
        private set

    lateinit var thumbnails: ThumbnailLoader
        private set

    override fun onCreate() {
        super.onCreate()
        repository = CameraRepository(this)
        thumbnails = ThumbnailLoader(repository)
    }
}