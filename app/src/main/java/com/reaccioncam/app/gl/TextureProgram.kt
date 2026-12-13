package com.reaccioncam.app.gl

import android.graphics.RectF
import android.opengl.GLES11Ext
import android.opengl.GLES20
import java.nio.FloatBuffer

/**
 * Programa GL que dibuja una textura externa (OES) dentro de un rectángulo.
 * Permite recortar (cover) y espejar la imagen.
 */
class TextureProgram {

    private val program: Int
    private val aPositionLoc: Int
    private val uTexMatrixLoc: Int
    private val uRectOffsetLoc: Int
    private val uRectScaleLoc: Int
    private val uUvScaleLoc: Int
    private val uTextureLoc: Int
    private val uViewSizeLoc: Int
    private val uCornerRadiusLoc: Int
    private val quad: FloatBuffer = GlUtil.createFloatBuffer(
        floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )
    )

    init {
        program = GlUtil.createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uRectOffsetLoc = GLES20.glGetUniformLocation(program, "uRectOffset")
        uRectScaleLoc = GLES20.glGetUniformLocation(program, "uRectScale")
        uUvScaleLoc = GLES20.glGetUniformLocation(program, "uUvScale")
        uTextureLoc = GLES20.glGetUniformLocation(program, "uTexture")
        uViewSizeLoc = GLES20.glGetUniformLocation(program, "uViewSize")
        uCornerRadiusLoc = GLES20.glGetUniformLocation(program, "uCornerRadius")
        if (aPositionLoc < 0 || uTexMatrixLoc < 0 || uRectOffsetLoc < 0 ||
            uRectScaleLoc < 0 || uUvScaleLoc < 0 || uTextureLoc < 0 ||
            uViewSizeLoc < 0 || uCornerRadiusLoc < 0
        ) {
            throw RuntimeException("No se encontraron todos los atributos del shader")
        }
    }

    /**
     * @param rect rectángulo destino en píxeles (coordenadas de la vista, origen arriba-izquierda)
     * @param uvScaleX factor de recorte horizontal (negativo para espejar)
     * @param uvScaleY factor de recorte vertical
     */
    fun draw(
        textureId: Int,
        texMatrix: FloatArray,
        rect: RectF,
        uvScaleX: Float,
        uvScaleY: Float,
        viewportWidth: Int,
        viewportHeight: Int,
        cornerRadiusPx: Float = 0f
    ) {
        GLES20.glUseProgram(program)

        val x0 = rect.left / viewportWidth * 2f - 1f
        val x1 = rect.right / viewportWidth * 2f - 1f
        val y0 = 1f - rect.bottom / viewportHeight * 2f
        val y1 = 1f - rect.top / viewportHeight * 2f

        GLES20.glUniform2f(uRectOffsetLoc, x0, y0)
        GLES20.glUniform2f(uRectScaleLoc, x1 - x0, y1 - y0)
        GLES20.glUniform2f(uUvScaleLoc, uvScaleX, uvScaleY)
        GLES20.glUniform2f(
            uViewSizeLoc,
            viewportWidth.toFloat(),
            viewportHeight.toFloat()
        )
        GLES20.glUniform1f(uCornerRadiusLoc, cornerRadiusPx)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(uTextureLoc, 0)

        quad.position(0)
        GLES20.glVertexAttribPointer(
            aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, quad
        )
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    fun release() {
        GLES20.glDeleteProgram(program)
    }

    companion object {
        private const val VERTEX_SHADER = """
            precision highp float;
            attribute vec2 aPosition;
            uniform vec2 uRectOffset;
            uniform vec2 uRectScale;
            uniform vec2 uUvScale;
            uniform vec2 uViewSize;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            varying vec2 vLocalPos;
            void main() {
                vec2 pos = uRectOffset + aPosition * uRectScale;
                gl_Position = vec4(pos, 0.0, 1.0);
                vec2 uv = (aPosition - 0.5) * uUvScale + 0.5;
                vTexCoord = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
                vLocalPos = aPosition * uViewSize;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying highp vec2 vTexCoord;
            varying highp vec2 vLocalPos;
            uniform samplerExternalOES uTexture;
            uniform highp vec2 uViewSize;
            uniform highp float uCornerRadius;
            void main() {
                if (uCornerRadius > 0.5) {
                    vec2 halfSize = uViewSize * 0.5;
                    vec2 q = abs(vLocalPos - halfSize) - (halfSize - uCornerRadius);
                    float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0)
                        - uCornerRadius;
                    if (dist > 0.0) discard;
                }
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}
