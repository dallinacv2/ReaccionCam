package com.reaccioncam.app.gl

import android.opengl.EGLSurface
import android.view.Surface

class WindowSurface(private val eglCore: EglCore, surface: Surface) {

    private var eglSurface: EGLSurface? = eglCore.createWindowSurface(surface)

    fun makeCurrent() {
        eglCore.makeCurrent(requireSurface())
    }

    fun setPresentationTime(nsecs: Long) {
        eglCore.setPresentationTime(requireSurface(), nsecs)
    }

    fun swapBuffers(): Boolean {
        return eglCore.swapBuffers(requireSurface())
    }

    fun release() {
        eglSurface?.let { eglCore.releaseSurface(it) }
        eglSurface = null
    }

    private fun requireSurface(): EGLSurface {
        return eglSurface ?: throw IllegalStateException("Superficie EGL ya liberada")
    }
}
