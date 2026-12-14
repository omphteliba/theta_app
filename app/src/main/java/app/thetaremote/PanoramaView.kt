package app.thetaremote

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Shows an equirectangular (2:1) 360° image.
 *
 * - 360° mode: the image is mapped onto the inside of a sphere; drag to look
 *   around, pinch to zoom (field of view).
 * - Flat mode: the whole panorama; pinch to zoom, drag to pan.
 * - Double tap switches between the two.
 */
class PanoramaView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    GLSurfaceView(context, attrs) {

    @Volatile private var yaw = 0f
    @Volatile private var pitch = 0f
    @Volatile private var fov = DEFAULT_FOV
    @Volatile private var flatZoom = 1f
    @Volatile private var panX = 0f
    @Volatile private var panY = 0f

    @Volatile var flat = false
        private set

    /** Called on the UI thread when the user switches mode by double tap. */
    var onModeChanged: ((flat: Boolean) -> Unit)? = null

    private val lock = Any()
    private var pending: Bitmap? = null
    private var hasPending = false

    init {
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true
        setRenderer(PanoRenderer())
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    /** Thread-safe; the bitmap is uploaded on the GL thread. null clears the view. */
    fun setBitmap(bitmap: Bitmap?) {
        synchronized(lock) {
            pending = bitmap
            hasPending = true
        }
        requestRender()
    }

    fun setFlat(value: Boolean) {
        flat = value
        resetView()
    }

    fun resetView() {
        yaw = 0f
        pitch = 0f
        fov = DEFAULT_FOV
        flatZoom = 1f
        panX = 0f
        panY = 0f
        requestRender()
    }

    // ------------------------------------------------------------ Gestures

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                if (flat) {
                    flatZoom = (flatZoom * d.scaleFactor).coerceIn(1f, 8f)
                    clampPan()
                } else {
                    fov = (fov / d.scaleFactor).coerceIn(MIN_FOV, MAX_FOV)
                }
                requestRender()
                return true
            }
        },
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (height == 0) return true
                if (flat) {
                    val k = 2f / height // pixels -> world units (ortho half-height is 1)
                    panX -= dx * k
                    panY += dy * k
                    clampPan()
                } else {
                    val k = fovY(width.toFloat() / height) / height // degrees per pixel
                    yaw = wrap(yaw + dx * k)
                    pitch = (pitch + dy * k).coerceIn(-89f, 89f)
                }
                requestRender()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                setFlat(!flat)
                onModeChanged?.invoke(flat)
                return true
            }
        },
    )

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }

    /** [fov] applies to the shorter screen side, so portrait mode doesn't become a narrow slit. */
    private fun fovY(aspect: Float): Float {
        if (aspect >= 1f) return fov
        val half = Math.toRadians(fov / 2.0)
        return Math.toDegrees(2 * kotlin.math.atan(kotlin.math.tan(half) / aspect)).toFloat().coerceAtMost(150f)
    }

    private fun wrap(deg: Float): Float = ((deg % 360f) + 540f) % 360f - 180f

    private fun fitScale(): Float {
        val aspect = if (height > 0) width.toFloat() / height else 1f
        return min(aspect, 2f) // quad is 2 x 1 world units, ortho is (2*aspect) x 2
    }

    private fun clampPan() {
        val s = fitScale() * flatZoom
        panX = panX.coerceIn(-s, s)
        panY = panY.coerceIn(-s / 2f, s / 2f)
    }

    // ------------------------------------------------------------ Renderer

    private inner class PanoRenderer : Renderer {
        private var program = 0
        private var aPos = 0
        private var aUv = 0
        private var uMvp = 0
        private var texture = 0
        private var texW = 0
        private var texH = 0
        private var current: Bitmap? = null
        private var viewW = 1
        private var viewH = 1

        private lateinit var sphere: FloatBuffer
        private lateinit var sphereIdx: ShortBuffer
        private var sphereCount = 0
        private lateinit var quad: FloatBuffer

        private val proj = FloatArray(16)
        private val view = FloatArray(16)
        private val mvp = FloatArray(16)

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            program = buildProgram()
            aPos = GLES20.glGetAttribLocation(program, "aPos")
            aUv = GLES20.glGetAttribLocation(program, "aUv")
            uMvp = GLES20.glGetUniformLocation(program, "uMvp")

            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            texture = ids[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            texW = 0
            texH = 0

            buildSphere()
            buildQuad()
            GLES20.glClearColor(0.067f, 0.067f, 0.067f, 1f)
            GLES20.glDisable(GLES20.GL_CULL_FACE)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)

            // New GL context: the last image has to be uploaded again.
            synchronized(lock) {
                if (!hasPending && current != null) {
                    pending = current
                    hasPending = true
                }
            }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewW = width
            viewH = height
            GLES20.glViewport(0, 0, width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            val bmp: Bitmap?
            val update: Boolean
            synchronized(lock) {
                bmp = pending
                update = hasPending
                pending = null
                hasPending = false
            }
            if (update) upload(bmp)

            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            if (current == null) return

            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
            val aspect = viewW.toFloat() / viewH

            if (flat) {
                Matrix.orthoM(proj, 0, -aspect, aspect, -1f, 1f, -1f, 1f)
                Matrix.setIdentityM(view, 0)
                Matrix.translateM(view, 0, panX, panY, 0f)
                val s = min(aspect, 2f) * flatZoom
                Matrix.scaleM(view, 0, s, s, 1f)
                Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)
                bind(quad)
                GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } else {
                Matrix.perspectiveM(proj, 0, fovY(aspect), aspect, 0.1f, 10f)
                Matrix.setIdentityM(view, 0)
                Matrix.rotateM(view, 0, pitch, 1f, 0f, 0f)
                Matrix.rotateM(view, 0, yaw, 0f, 1f, 0f)
                Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)
                bind(sphere)
                GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
                sphereIdx.position(0)
                GLES20.glDrawElements(GLES20.GL_TRIANGLES, sphereCount, GLES20.GL_UNSIGNED_SHORT, sphereIdx)
            }
        }

        private fun upload(bmp: Bitmap?) {
            current = bmp
            if (bmp == null || bmp.isRecycled) {
                current = null
                return
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
            if (bmp.width == texW && bmp.height == texH) {
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bmp)
            } else {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                texW = bmp.width
                texH = bmp.height
            }
        }

        private fun bind(buf: FloatBuffer) {
            buf.position(0)
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, STRIDE, buf)
            GLES20.glEnableVertexAttribArray(aPos)
            buf.position(3)
            GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, STRIDE, buf)
            GLES20.glEnableVertexAttribArray(aUv)
        }

        /** Sphere seen from the inside; u=0.5 of the image is straight ahead (-Z), u=0.75 to the right (+X). */
        private fun buildSphere() {
            val lat = 48
            val lon = 96
            val r = 5f
            val verts = FloatArray((lat + 1) * (lon + 1) * 5)
            var k = 0
            for (i in 0..lat) {
                val v = i.toFloat() / lat
                val beta = (0.5 - v) * PI
                for (j in 0..lon) {
                    val u = j.toFloat() / lon
                    val lambda = (u - 0.5) * 2 * PI
                    verts[k++] = (sin(lambda) * cos(beta) * r).toFloat()
                    verts[k++] = (sin(beta) * r).toFloat()
                    verts[k++] = (-cos(lambda) * cos(beta) * r).toFloat()
                    verts[k++] = u
                    verts[k++] = v
                }
            }
            val idx = ShortArray(lat * lon * 6)
            k = 0
            for (i in 0 until lat) {
                for (j in 0 until lon) {
                    val a = i * (lon + 1) + j
                    val b = a + lon + 1
                    idx[k++] = a.toShort(); idx[k++] = b.toShort(); idx[k++] = (a + 1).toShort()
                    idx[k++] = (a + 1).toShort(); idx[k++] = b.toShort(); idx[k++] = (b + 1).toShort()
                }
            }
            sphere = floatBuffer(verts)
            sphereIdx = ByteBuffer.allocateDirect(idx.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
                .apply { put(idx); position(0) }
            sphereCount = idx.size
        }

        /** 2 x 1 quad for the flat view, top-left of the image at the top-left corner. */
        private fun buildQuad() {
            quad = floatBuffer(
                floatArrayOf(
                    -1f, 0.5f, 0f, 0f, 0f,
                    -1f, -0.5f, 0f, 0f, 1f,
                    1f, 0.5f, 0f, 1f, 0f,
                    1f, -0.5f, 0f, 1f, 1f,
                ),
            )
        }

        private fun floatBuffer(a: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                .apply { put(a); position(0) }

        private fun buildProgram(): Int {
            val vs = compile(
                GLES20.GL_VERTEX_SHADER,
                """
                attribute vec3 aPos;
                attribute vec2 aUv;
                uniform mat4 uMvp;
                varying vec2 vUv;
                void main() {
                    vUv = aUv;
                    gl_Position = uMvp * vec4(aPos, 1.0);
                }
                """.trimIndent(),
            )
            val fs = compile(
                GLES20.GL_FRAGMENT_SHADER,
                """
                precision mediump float;
                uniform sampler2D uTex;
                varying vec2 vUv;
                void main() {
                    gl_FragColor = texture2D(uTex, vUv);
                }
                """.trimIndent(),
            )
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, vs)
            GLES20.glAttachShader(p, fs)
            GLES20.glLinkProgram(p)
            return p
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            return s
        }
    }

    companion object {
        private const val STRIDE = 5 * 4
        private const val DEFAULT_FOV = 90f
        private const val MIN_FOV = 20f
        private const val MAX_FOV = 120f
    }
}
