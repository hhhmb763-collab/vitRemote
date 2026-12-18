package com.vvtool.vitremote

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle

/** Invisible activity that shows the system "start screen capture" consent dialog. */
class ProjectionActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), 1)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        Diag.log("capture", "系统屏幕授权返回 resultCode=$resultCode data=${data != null}")
        if (resultCode == RESULT_OK && data != null) CaptureService.start(this, resultCode, data)
        else RemoteService.instance?.notifyAll("err", "手机上拒绝了屏幕采集授权")
        finish()
    }
}
