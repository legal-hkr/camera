package sh.hnet.camera.processing

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLES31
import android.opengl.GLUtils
import java.io.File
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * An OpenGL ES 3.1 context of its own (no window: a 1 × 1 pbuffer) for compute shaders, used from one thread only – the one that made it. Programs are
 * compiled once and kept; textures are made and deleted by the caller ([Texture.close]). With [share], its textures are the other context's too (a series'
 * frames uploaded on one thread while another develops); what one context wrote is seen by the other once it has finished ([finish]).
 */
internal class Gpu(share: Gpu? = null, private val cache: File? = null) : AutoCloseable {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: android.opengl.EGLContext
    private val surface: android.opengl.EGLSurface
    private val programs = HashMap<String, Int>()

    /** Every texture made and not yet closed: a development that fails half-way closes what it left ([closeAll]). A shared one may be closed on the other thread. */
    private val live = LinkedHashSet<Texture>()
    private val forget: (Texture) -> Unit = { synchronized(live) { live -= it } }

    private fun keep(texture: Texture) = texture.also {
        synchronized(live) { live += it }
        onAllocate?.invoke()
    }

    /** Called after every texture made (the development's peak of memory). */
    @Volatile
    var onAllocate: (() -> Unit)? = null

    /** The textures made and not yet closed (what a step that failed left behind is what it adds to them). */
    fun open(): Set<Texture> = synchronized(live) { live.toSet() }

    /** Programs compiled (or loaded) ahead of their first use; one the driver refuses is left for its step to fail on (and fall back). */
    fun prepare(sources: List<String>) = sources.forEach { val _ = runCatching { program(it) } }

    /** A program compiled (or loaded) now, so a driver's refusal comes before a step that can't be undone. */
    fun compile(source: String) {
        program(source)
    }

    init {
        check(EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0)) { "EGL not initialized" }
        var made: android.opengl.EGLContext = EGL14.EGL_NO_CONTEXT
        var pbuffer: android.opengl.EGLSurface = EGL14.EGL_NO_SURFACE
        try {
            val configs = arrayOfNulls<EGLConfig>(1)
            val found = IntArray(1)
            EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE), 0, configs, 0, 1, found, 0)
            val config = checkNotNull(configs[0]) { "no OpenGL ES 3 configuration" }
            made = EGL14.eglCreateContext(display, config, share?.context ?: EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            check(made != EGL14.EGL_NO_CONTEXT) { "no EGL context (0x${Integer.toHexString(EGL14.eglGetError())})" }
            pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            check(pbuffer != EGL14.EGL_NO_SURFACE) { "no EGL surface (0x${Integer.toHexString(EGL14.eglGetError())})" }
            check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, made)) { "EGL context not made current" }
            val version = GLES20.glGetString(GLES20.GL_VERSION).orEmpty()
            check("OpenGL ES 3.1" in version || "OpenGL ES 3.2" in version) { "no OpenGL ES 3.1 ($version)" }
            // Some programs run 256 invocations a group (16 × 16, 64 × 4); ES 3.1 promises only 128: such a GPU says so here, not by a failed step later
            val invocations = IntArray(1).also { GLES20.glGetIntegerv(GLES31.GL_MAX_COMPUTE_WORK_GROUP_INVOCATIONS, it, 0) }[0]
            check(invocations >= WORK_GROUP_INVOCATIONS) { "work groups of at most $invocations invocations" }
        } catch (e: Exception) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
            if (made != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, made)
            EGL14.eglTerminate(display)
            throw e
        }
        context = made
        surface = pbuffer
    }

    val renderer: String get() = GLES20.glGetString(GLES20.GL_RENDERER).orEmpty()

    /** The largest texture side this context takes (asked once, on the thread that holds the context). */
    val maxTextureSize: Int by lazy { IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, it, 0) }[0] }

    /** A texture of [format] (sized internal format); single-level, nearest sampling. */
    fun texture(width: Int, height: Int, format: Int): Texture {
        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0])
        GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, format, width, height)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return keep(Texture(id[0], width, height, format, onClose = forget))
    }

    /** An array of [layers] textures of one size (the frames of a series), each filled by [uploadLayer]. */
    fun textureArray(width: Int, height: Int, layers: Int, format: Int): Texture {
        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        GLES20.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, id[0])
        GLES30.glTexStorage3D(GLES30.GL_TEXTURE_2D_ARRAY, 1, format, width, height, layers)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        // Not left bound: a binding in this context would keep the array alive after the other context deleted it
        GLES20.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, 0)
        return keep(Texture(id[0], width, height, format, layers, GLES30.GL_TEXTURE_2D_ARRAY, onClose = forget))
    }

    /** Fills one layer from client memory; [rowLength] the source's row in pixels where its rows are padded (0: packed). */
    fun uploadLayer(texture: Texture, layer: Int, format: Int, type: Int, data: Buffer, alignment: Int = 4, rowLength: Int = 0) {
        GLES20.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, texture.id)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, alignment)
        GLES20.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, rowLength)
        GLES30.glTexSubImage3D(GLES30.GL_TEXTURE_2D_ARRAY, 0, 0, 0, layer, texture.width, texture.height, 1, format, type, data.position(0))
        GLES20.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        GLES20.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, 0)
    }

    /** Closes every texture of this context still open (after a failed development). */
    fun closeAll() = synchronized(live) { live.toList() }.forEach { it.close() }

    /** The bytes the open textures take (for reports: how close a development comes to the phone's memory). */
    val liveBytes: Long get() = synchronized(live) { live.sumOf { it.width.toLong() * it.height * it.layers * bytesPerPixel(it.format) } }

    private fun bytesPerPixel(format: Int) = when (format) {
        GLES30.GL_R16UI -> 2
        GLES30.GL_R32F, GLES30.GL_R32UI, GLES30.GL_RGBA8 -> 4
        GLES30.GL_RGBA16F, GLES30.GL_RG32F -> 8
        else -> 16
    }

    /** Fills an RGBA8 texture of the bitmap's size from an ARGB_8888 bitmap (its bytes as they are: R, G, B, A). */
    fun upload(texture: Texture, bitmap: Bitmap) {
        require(bitmap.config == Bitmap.Config.ARGB_8888 && bitmap.width == texture.width && bitmap.height == texture.height) { "bitmap doesn't fit the texture" }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture.id)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
        GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
    }

    /** Fills a texture from client memory ([format]/[type] as glTexSubImage2D takes them; rows tightly packed). */
    fun upload(texture: Texture, format: Int, type: Int, data: Buffer, alignment: Int = 4) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture.id)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, alignment)
        GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, texture.width, texture.height, format, type, data.position(0))
    }

    /**
     * Runs a compute program over [width] × [height] invocations (8 × 8 groups): [samplers] bound to texture units in order (the shader's `binding`s
     * follow the same order), [images] to image units (written or read as their format), then [uniforms] set while the program is in use.
     */
    fun run(
        source: String,
        width: Int,
        height: Int,
        samplers: List<Texture> = emptyList(),
        images: List<Texture> = emptyList(),
        uniforms: Uniforms.() -> Unit = {},
    ) {
        val program = program(source)
        GLES20.glUseProgram(program)
        samplers.forEachIndexed { unit, texture ->
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
            GLES20.glBindTexture(texture.target, texture.id)
        }
        images.forEachIndexed { unit, texture -> GLES31.glBindImageTexture(unit, texture.id, 0, false, 0, GLES31.GL_READ_WRITE, texture.format) }
        Uniforms(program).uniforms()
        GLES31.glDispatchCompute((width + 7) / 8, (height + 7) / 8, 1)
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
    }

    /** Runs a program in [groupsX] × [groupsY] work groups (the program's own group size, e.g. one 16 × 16 group per tile). */
    fun runGroups(source: String, groupsX: Int, groupsY: Int, samplers: List<Texture>, images: List<Texture>, uniforms: Uniforms.() -> Unit = {}) {
        val program = program(source)
        GLES20.glUseProgram(program)
        samplers.forEachIndexed { unit, texture ->
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
            GLES20.glBindTexture(texture.target, texture.id)
        }
        images.forEachIndexed { unit, texture -> GLES31.glBindImageTexture(unit, texture.id, 0, false, 0, GLES31.GL_READ_WRITE, texture.format) }
        Uniforms(program).uniforms()
        GLES31.glDispatchCompute(groupsX, groupsY, 1)
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    /** Runs a program with one invocation per row or column (a running sum along it): [count] invocations in groups of 64. */
    fun runLines(source: String, count: Int, samplers: List<Texture>, images: List<Texture>, uniforms: Uniforms.() -> Unit = {}) {
        val program = program(source)
        GLES20.glUseProgram(program)
        samplers.forEachIndexed { unit, texture ->
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
            GLES20.glBindTexture(texture.target, texture.id)
        }
        images.forEachIndexed { unit, texture -> GLES31.glBindImageTexture(unit, texture.id, 0, false, 0, GLES31.GL_READ_WRITE, texture.format) }
        Uniforms(program).uniforms()
        GLES31.glDispatchCompute((count + 63) / 64, 1, 1)
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    /** A small float texture's values (up to four channels, [channels] of them kept) read back through a storage buffer, row by row. */
    fun read(texture: Texture, channels: Int): FloatArray {
        val w = texture.width
        val h = texture.height
        val out = FloatArray(w * h * channels)
        // In bands of rows a storage block may hold (16 bytes a texel; the guaranteed least is 128 MB, about 8 Mpx a band)
        val bandRows = (maxStorageBlock / (w.toLong() * 16)).toInt().coerceIn(1, h)
        val buffer = IntArray(1)
        GLES20.glGenBuffers(1, buffer, 0)
        try {
            GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffer[0])
            GLES20.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, w * bandRows * 16, null, GLES30.GL_STREAM_READ)
            var first = 0
            while (first < h) {
                val rows = minOf(bandRows, h - first)
                GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, buffer[0])
                run(Shaders.READ_BACK, w, rows, samplers = listOf(texture)) {
                    int("firstRow", first)
                    int("rows", rows)
                }
                // The shader's writes visible to the mapping (a shader-storage barrier only covers later shaders)
                GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
                GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffer[0])
                val mapped = checkNotNull(GLES30.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, w * rows * 16, GLES30.GL_MAP_READ_BIT) as ByteBuffer?) { "read-back not mapped" }
                val floats = mapped.order(ByteOrder.nativeOrder()).asFloatBuffer()
                val base = first * w * channels
                if (channels == 4) {
                    floats.get(out, base, w * rows * 4)
                } else {
                    // Straight from the mapping: no full four-channel copy on the Java heap
                    for (i in 0 until w * rows) for (c in 0 until channels) out[base + i * channels + c] = floats.get(i * 4 + c)
                }
                GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
                first += rows
            }
            return out
        } finally {
            GLES20.glDeleteBuffers(1, buffer, 0)
        }
    }

    /** The largest storage block a shader may write (the read-back's band). */
    private val maxStorageBlock: Long by lazy {
        val v = IntArray(1)
        GLES20.glGetIntegerv(GLES31.GL_MAX_SHADER_STORAGE_BLOCK_SIZE, v, 0)
        (v[0].toLong() and 0xffffffffL).coerceAtLeast(16L * 1024 * 1024)
    }

    /** An RGBA8 texture's bytes (row by row, top row first as the picture's) through a framebuffer. */
    fun readRgba8(texture: Texture): ByteBuffer {
        // The image stores visible to glReadPixels
        GLES31.glMemoryBarrier(GLES31.GL_FRAMEBUFFER_BARRIER_BIT or GLES31.GL_PIXEL_BUFFER_BARRIER_BIT)
        val framebuffer = IntArray(1)
        GLES20.glGenFramebuffers(1, framebuffer, 0)
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer[0])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texture.id, 0)
            val out = ByteBuffer.allocateDirect(texture.width * texture.height * 4).order(ByteOrder.nativeOrder())
            GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 4)
            GLES20.glReadPixels(0, 0, texture.width, texture.height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, out)
            return out
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, framebuffer, 0)
        }
    }

    /** Waits until the GPU has done everything asked so far (for timing). */
    fun finish() = GLES20.glFinish()

    /** Sends what was asked so far to the GPU without waiting: it works on it while this thread does something else. */
    fun flush() = GLES20.glFlush()

    /**
     * The first GL error since the last call, including one set aside while a program was loaded or stored ([pending]); the others queued are cleared with
     * it – the GL keeps a flag per kind of error, and one left queued came back at the next check as that step's own (a series' frames refused one after
     * another for an old error).
     */
    fun error(): Int {
        var first = pending
        pending = GLES20.GL_NO_ERROR
        repeat(MAX_QUEUED_ERRORS) {
            val next = GLES20.glGetError()
            if (next == GLES20.GL_NO_ERROR) return first
            if (first == GLES20.GL_NO_ERROR) first = next
        }
        return first
    }

    /** An error the development left before a program's binary was handled: kept, so [error] still reports it after that handling clears its own. */
    private var pending = GLES20.GL_NO_ERROR

    /** An error read by a step that can do without its own work (D39's mapping) put back, so the development still reports one from before it. */
    fun restoreError(error: Int) {
        if (pending == GLES20.GL_NO_ERROR) pending = error
    }

    private fun setAsidePendingError() {
        val now = GLES20.glGetError()
        if (pending == GLES20.GL_NO_ERROR) pending = now
    }

    /**
     * Lets go of every binding this context holds: a texture another context deletes stays allocated while it is bound here (the upload context had kept
     * a whole series' frames, 200 MB, through the development).
     */
    fun unbind() {
        for (unit in 0 until SAMPLER_UNITS) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            GLES20.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, 0)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        for (unit in 0 until IMAGE_UNITS) GLES31.glBindImageTexture(unit, 0, 0, false, 0, GLES31.GL_READ_ONLY, GLES30.GL_R32F)
    }

    /**
     * A program: compiled once per context, and kept on disk in [cache] as the driver's binary (keyed by the source, the GPU and the driver's version), so
     * a new process loads it instead of compiling again (the first photo after a start paid for every program's compilation).
     */
    private fun program(source: String): Int = programs.getOrPut(source) {
        sweepCache()
        val file = cache?.let { File(it, key(source) + ".bin") }
        file?.let { loaded(it)?.also { _ -> file.setLastModified(System.currentTimeMillis()) } } ?: compiled(source).also { program -> file?.let { store(program, it) } }
    }

    private var swept = false

    /** Once per context: binaries no process has loaded for [CACHE_DAYS] days go (those of programs an update changed, of an older driver). */
    private fun sweepCache() {
        if (swept) return
        swept = true
        val dir = cache ?: return
        val before = System.currentTimeMillis() - CACHE_DAYS * 86_400_000L
        dir.listFiles { f -> f.name.endsWith(".bin") && f.lastModified() < before }?.forEach { it.delete() }
    }

    private fun key(source: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in listOf(source, renderer, GLES20.glGetString(GLES20.GL_VERSION).orEmpty())) digest.update(part.toByteArray())
        return java.util.HexFormat.of().formatHex(digest.digest())
    }

    /** A program from its stored binary; null when there is none or the driver refuses it (another driver version: compiled again). */
    private fun loaded(file: File): Int? {
        if (!file.isFile) return null
        setAsidePendingError()
        val bytes = runCatching { file.readBytes() }.getOrNull()?.takeIf { it.size > 4 } ?: return null
        val format = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val binary = ByteBuffer.allocateDirect(bytes.size - 4).order(ByteOrder.nativeOrder()).put(bytes, 4, bytes.size - 4).position(0)
        val program = GLES20.glCreateProgram()
        GLES30.glProgramBinary(program, format, binary, bytes.size - 4)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
        // A refused binary leaves an error behind: cleared, it isn't the development's
        GLES20.glGetError()
        if (ok[0] == 0) {
            GLES20.glDeleteProgram(program)
            file.delete()
            return null
        }
        return program
    }

    private fun store(program: Int, file: File) {
        setAsidePendingError()
        val _ = runCatching {
            val length = IntArray(1)
            GLES20.glGetProgramiv(program, GLES30.GL_PROGRAM_BINARY_LENGTH, length, 0)
            if (length[0] <= 0) return
            val binary = ByteBuffer.allocateDirect(length[0]).order(ByteOrder.nativeOrder())
            val written = IntArray(1)
            val format = IntArray(1)
            GLES30.glGetProgramBinary(program, length[0], written, 0, format, 0, binary)
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR || written[0] <= 0) return@runCatching
            val bytes = ByteArray(4 + written[0])
            ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(format[0])
            binary.position(0)
            binary.get(bytes, 4, written[0])
            file.parentFile?.mkdirs()
            // Whole or not at all: another process may read it meanwhile, and the other context may be writing the same program now
            val part = File(file.path + "." + System.nanoTime() + ".part")
            part.writeBytes(bytes)
            if (!part.renameTo(file)) part.delete()
        }
    }

    private fun compiled(source: String): Int {
        val shader = GLES20.glCreateShader(GLES31.GL_COMPUTE_SHADER)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("shader: $log\n${source.lineSequence().take(3).joinToString(" ")}")
        }
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, shader)
        if (cache != null) GLES30.glProgramParameteri(program, GLES30.GL_PROGRAM_BINARY_RETRIEVABLE_HINT, GLES20.GL_TRUE)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(shader)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            error("program: $log")
        }
        return program
    }

    private companion object {
        /** Days a stored program's binary is kept without being loaded. */
        const val CACHE_DAYS = 30

        /** Texture and image units the programs bind (at most seven samplers – D58's collapse – and three images, the chroma steps). */
        const val SAMPLER_UNITS = 7
        const val IMAGE_UNITS = 3

        /** The largest work group the programs use. */
        const val WORK_GROUP_INVOCATIONS = 256

        /** More GL error flags than a context can hold at once (one per kind). */
        const val MAX_QUEUED_ERRORS = 8
    }

    override fun close() {
        closeAll()
        programs.values.forEach { GLES20.glDeleteProgram(it) }
        programs.clear()
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
    }
}

/** A GPU texture (or an array of [layers]); deleted by [close] (once). */
internal class Texture(
    val id: Int,
    val width: Int,
    val height: Int,
    val format: Int,
    val layers: Int = 1,
    val target: Int = GLES20.GL_TEXTURE_2D,
    private val onClose: (Texture) -> Unit,
) : AutoCloseable {
    @Volatile
    var closed = false
        private set

    private val closing = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun close() {
        // Once, whichever thread comes first: a second delete could take a name the GL has given another texture meanwhile
        if (!closing.compareAndSet(false, true)) return
        closed = true
        GLES20.glDeleteTextures(1, intArrayOf(id), 0)
        onClose(this)
    }
}

/** Sets a program's uniforms by name. */
internal class Uniforms(private val program: Int) {
    private fun at(name: String) = GLES20.glGetUniformLocation(program, name)

    fun int(name: String, value: Int) = GLES20.glUniform1i(at(name), value)

    fun ints(name: String, vararg values: Int) = when (values.size) {
        2 -> GLES20.glUniform2i(at(name), values[0], values[1])
        3 -> GLES20.glUniform3i(at(name), values[0], values[1], values[2])
        4 -> GLES20.glUniform4i(at(name), values[0], values[1], values[2], values[3])
        else -> GLES20.glUniform1iv(at(name), values.size, values, 0)
    }

    fun float(name: String, value: Float) = GLES20.glUniform1f(at(name), value)

    fun vec(name: String, vararg values: Float) = when (values.size) {
        2 -> GLES20.glUniform2f(at(name), values[0], values[1])
        3 -> GLES20.glUniform3f(at(name), values[0], values[1], values[2])
        4 -> GLES20.glUniform4f(at(name), values[0], values[1], values[2], values[3])
        else -> error("vec of ${values.size}")
    }

    fun floats(name: String, values: FloatArray) {
        require(values.isNotEmpty()) { "$name: no values" }
        GLES20.glUniform1fv(at(name), values.size, values, 0)
    }

    /** An array of vec4 given as 4 × n floats. */
    fun vec4s(name: String, values: FloatArray) {
        // A short array would leave the last vector's values to whatever follows (or nothing set at all)
        require(values.isNotEmpty() && values.size % 4 == 0) { "$name: ${values.size} values, not vec4s" }
        GLES20.glUniform4fv(at(name), values.size / 4, values, 0)
    }

    /** A 3 × 3 matrix given row by row. */
    fun mat3(name: String, rows: FloatArray) {
        require(rows.size == 9) { "$name: ${rows.size} values, not a 3 × 3 matrix" }
        GLES20.glUniformMatrix3fv(at(name), 1, true, rows, 0)
    }
}
