package com.sadacam

import android.graphics.SurfaceTexture
import android.opengl.*
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Pro Studio OpenGL ES 2.0 Shader Pipeline:
 * - 3 Studio Cinema LUTs (Warm Film, Studio Clean, Moody Night) + Natural
 * - Real-time Edge-Preserving Skin Smoothing (Face Beauty)
 * - Soft Filmic Vignette
 */
class GlPipeline(private val previewSurface: Surface) {

    @Volatile var lutMode: Int = CinemaLut.WARM_FILM.id
    @Volatile var skinSmooth: Float = 0.35f // 0f..1f

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var oesTextureId = 0
    private var uTexMatrixLoc = -1
    private var uLutModeLoc = -1
    private var uSkinSmoothLoc = -1
    private var uTexelSizeLoc = -1
    private var aPosLoc = -1
    private var aTexLoc = -1

    private val texMatrix = FloatArray(16)
    private val vertexBuf: FloatBuffer
    private val texCoordBuf: FloatBuffer

    init {
        val vertices = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val texCoords = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        vertexBuf = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().put(vertices).apply { position(0) }
        texCoordBuf = ByteBuffer.allocateDirect(texCoords.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().put(texCoords).apply { position(0) }
        initEgl()
        initGl()
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        eglConfig = configs[0]

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, previewSurface, surfAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
    }

    private fun initGl() {
        val vShader = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            varying vec2 vScreenCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
                vScreenCoord = aPosition.xy * 0.5 + 0.5;
            }
        """.trimIndent()

        val fShader = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            uniform float uLutMode;
            uniform float uSkinSmooth;
            uniform vec2 uTexelSize;
            varying vec2 vTexCoord;
            varying vec2 vScreenCoord;

            vec3 bilateralSmooth(vec3 center, vec2 uv) {
                vec2 o1 = vec2(uTexelSize.x * 2.2, 0.0);
                vec2 o2 = vec2(0.0, uTexelSize.y * 2.2);
                vec3 s1 = texture2D(sTexture, uv + o1).rgb;
                vec3 s2 = texture2D(sTexture, uv - o1).rgb;
                vec3 s3 = texture2D(sTexture, uv + o2).rgb;
                vec3 s4 = texture2D(sTexture, uv - o2).rgb;

                float w1 = exp(-dot(s1 - center, s1 - center) * 38.0);
                float w2 = exp(-dot(s2 - center, s2 - center) * 38.0);
                float w3 = exp(-dot(s3 - center, s3 - center) * 38.0);
                float w4 = exp(-dot(s4 - center, s4 - center) * 38.0);
                float wSum = 1.0 + w1 + w2 + w3 + w4;
                return (center + s1 * w1 + s2 * w2 + s3 * w3 + s4 * w4) / wSum;
            }

            void main() {
                vec3 col = texture2D(sTexture, vTexCoord).rgb;

                if (uSkinSmooth > 0.02) {
                    vec3 smoothed = bilateralSmooth(col, vTexCoord);
                    col = mix(col, smoothed, uSkinSmooth * 0.75);
                }

                float lum = dot(col, vec3(0.299, 0.587, 0.114));
                float dist = distance(vScreenCoord, vec2(0.5, 0.5));

                if (uLutMode > 0.5 && uLutMode < 1.5) {
                    // 1: Warm Film
                    col = col * col * (3.0 - 2.0 * col);
                    col *= mix(vec3(0.91, 1.00, 1.05), vec3(1.07, 1.01, 0.92), smoothstep(0.15, 0.85, lum));
                    float g = dot(col, vec3(0.299, 0.587, 0.114));
                    col = mix(vec3(g), col, 1.10);
                    col *= mix(0.72, 1.0, smoothstep(0.88, 0.34, dist));
                } else if (uLutMode >= 1.5 && uLutMode < 2.5) {
                    // 2: Studio Clean
                    col = mix(col, col * col * (3.0 - 2.0 * col), 0.45);
                    col *= vec3(1.02, 1.01, 1.00);
                    float g = dot(col, vec3(0.299, 0.587, 0.114));
                    col = mix(vec3(g), col, 1.06);
                    col *= mix(0.86, 1.0, smoothstep(0.92, 0.40, dist));
                } else if (uLutMode >= 2.5) {
                    // 3: Moody Night
                    col = pow(col, vec3(1.08));
                    col = col * col * (3.0 - 2.0 * col);
                    col *= mix(vec3(0.88, 0.95, 1.06), vec3(1.08, 0.99, 0.88), smoothstep(0.2, 0.85, lum));
                    col *= mix(0.62, 1.0, smoothstep(0.82, 0.30, dist));
                }

                gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
            }
        """.trimIndent()

        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vShader)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fShader)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)

        aPosLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uLutModeLoc = GLES20.glGetUniformLocation(program, "uLutMode")
        uSkinSmoothLoc = GLES20.glGetUniformLocation(program, "uSkinSmooth")
        uTexelSizeLoc = GLES20.glGetUniformLocation(program, "uTexelSize")

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    fun getOesTextureId(): Int = oesTextureId

    fun setEncoderSurface(surface: Surface?) {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
        if (surface != null) {
            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, surfAttribs, 0)
        }
    }

    fun drawFrame(surfaceTexture: SurfaceTexture, previewW: Int, previewH: Int, encW: Int, encH: Int) {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return
        try {
            EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(texMatrix)

            GLES20.glViewport(0, 0, previewW, previewH)
            renderQuad(previewW, previewH)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)

            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
                GLES20.glViewport(0, 0, encW, encH)
                renderQuad(encW, encH)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, System.nanoTime())
                EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
            }
        } catch (_: Exception) {}
    }

    private fun renderQuad(w: Int, h: Int) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES20.glUniform1f(uLutModeLoc, lutMode.toFloat())
        GLES20.glUniform1f(uSkinSmoothLoc, skinSmooth)
        GLES20.glUniform2f(uTexelSizeLoc, 1f / maxOf(1, w), 1f / maxOf(1, h))

        GLES20.glEnableVertexAttribArray(aPosLoc)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuf)
        GLES20.glEnableVertexAttribArray(aTexLoc)
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuf)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPosLoc)
        GLES20.glDisableVertexAttribArray(aTexLoc)
    }

    fun release() {
        setEncoderSurface(null)
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
        }
        if (eglContext != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            eglContext = EGL14.EGL_NO_CONTEXT
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }
}
