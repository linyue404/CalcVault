package com.tools.simplecalculator.crypto

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * 把任意 InputStream 流式加密成 .cvf 文件。
 *
 * 关键点：全程不落明文。明文只在 64KB 缓冲区里存在，加密后立刻写出。
 * 先写同目录 .tmp 再 rename，避免导入中途断电留下半截文件。
 */
object CvFileWriter {

    private const val EMPTY = 0

    fun write(
        target: File,
        spaceId: Int,
        vaultKey: ByteArray,
        mime: String,
        input: InputStream
    ): Long {
        require(vaultKey.size == KEY_BYTES) { "bad vault key" }
        val parent = target.parentFile ?: throw IOException("target has no parent")
        parent.mkdirs()

        val tmp = File(parent, target.name + ".tmp")
        val dek = Bytes.random(KEY_BYTES)
        val baseNonce = Bytes.random(8)
        val dekNonce = Bytes.random(NONCE_BYTES)
        val header = ByteArray(CvFormat.HEADER)

        System.arraycopy(
            CvFormat.MAGIC.toByteArray(Charsets.US_ASCII), 0,
            header, CvFormat.O_MAGIC, 4
        )
        header[CvFormat.O_VERSION] = CvFormat.VERSION.toByte()
        header[CvFormat.O_SPACE] = spaceId.toByte()
        header[CvFormat.O_FLAGS] = 0x01
        Bytes.putInt(header, CvFormat.O_CHUNK, CvFormat.CHUNK)
        System.arraycopy(baseNonce, 0, header, CvFormat.O_BASE_NONCE, 8)
        System.arraycopy(dekNonce, 0, header, CvFormat.O_DEK_NONCE, NONCE_BYTES)

        // 用 vaultKey 包裹每个文件独立的 DEK：改密码不必重加密所有照片
        val dekSealed = Aead.seal(vaultKey, dekNonce, dek, header.copyOfRange(0, CvFormat.DEK_AAD_LEN))
        System.arraycopy(dekSealed, 0, header, CvFormat.O_DEK_CT, KEY_BYTES)
        System.arraycopy(dekSealed, KEY_BYTES, header, CvFormat.O_DEK_TAG, TAG_BYTES)

        val meta = mime.toByteArray(Charsets.US_ASCII).let {
            if (it.size > CvFormat.META_MAX) it.copyOf(CvFormat.META_MAX) else it
        }
        header[CvFormat.O_META_LEN] = meta.size.toByte()
        System.arraycopy(meta, 0, header, CvFormat.O_META, meta.size)

        var plainSize = 0L
        try {
            val fos = FileOutputStream(tmp)
            try {
                fos.write(header)

                val bufA = ByteArray(CvFormat.CHUNK)
                val bufB = ByteArray(CvFormat.CHUNK)
                var cur = bufA
                var nxt = bufB
                var curLen = readFully(input, cur)
                var counter = 0

                while (true) {
                    val nextLen = readFully(input, nxt)   // 前瞻一块，才知道当前块是不是最后一块
                    val last = nextLen == EMPTY
                    val plain = if (curLen == CvFormat.CHUNK) cur else cur.copyOf(curLen)

                    val sealed = Aead.seal(
                        dek,
                        CvFormat.chunkNonce(baseNonce, counter),
                        plain,
                        CvFormat.chunkAad(header, counter, last)
                    )
                    fos.write(sealed)
                    plainSize += curLen
                    counter++

                    if (last) break
                    val swap = cur; cur = nxt; nxt = swap
                    curLen = nextLen
                }

                fos.flush()
                fos.fd.sync()
            } finally {
                fos.close()
            }

            // plainSize 写在未认证区（120..128），只作进度提示；改它只会让读取端报"文件损坏"
            RandomAccessFile(tmp, "rw").use { raf ->
                raf.seek(CvFormat.O_PLAIN_SIZE.toLong())
                raf.writeLong(plainSize)
                raf.fd.sync()
            }

            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            return plainSize
        } catch (e: Exception) {
            tmp.delete()
            throw e
        } finally {
            Bytes.wipe(dek, baseNonce)
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n < 0) break
            read += n
        }
        return read
    }
}

/**
 * 把 .cvf 解密成 InputStream，供 BitmapFactory 直接解码 —— 明文永远不会写进任何文件。
 *
 * 分块数量由文件长度反推（不依赖 plainSize 提示），
 * 所以删掉尾部一块会导致最后一块 isLast 标志不匹配，而不是"静默少一张"。
 */
class CvFileReader private constructor(
    private val file: File,
    private val header: ByteArray,
    private val dek: ByteArray,
    private val baseNonce: ByteArray,
    private val chunkCount: Int,
    private val lastChunkLen: Int,
    val mime: String,
    val plainSizeHint: Long
) : Closeable {

    companion object {
        private val EMPTY = ByteArray(0)

        fun open(file: File, spaceId: Int, vaultKey: ByteArray): CvFileReader {
            require(vaultKey.size == KEY_BYTES) { "bad vault key" }
            val len = file.length()
            if (len < CvFormat.HEADER) throw IOException("file too short")

            val header = ByteArray(CvFormat.HEADER)
            FileInputStream(file).use { ins ->
                var read = 0
                while (read < CvFormat.HEADER) {
                    val n = ins.read(header, read, CvFormat.HEADER - read)
                    if (n < 0) throw IOException("truncated header")
                    read += n
                }
            }

            if (String(header, 0, 4, Charsets.US_ASCII) != CvFormat.MAGIC) {
                throw IOException("bad magic")
            }
            if (header[CvFormat.O_VERSION].toInt() != CvFormat.VERSION) {
                throw IOException("unsupported version")
            }
            if (header[CvFormat.O_SPACE].toInt() != spaceId) {
                throw IOException("space mismatch")   // 假空间的文件混进真空间，直接拒绝
            }

            val dekNonce = header.copyOfRange(CvFormat.O_DEK_NONCE, CvFormat.O_DEK_NONCE + NONCE_BYTES)
            val dekSealed = header.copyOfRange(CvFormat.O_DEK_CT, CvFormat.O_DEK_CT + KEY_BYTES + TAG_BYTES)
            val dek = try {
                Aead.open(vaultKey, dekNonce, dekSealed, header.copyOfRange(0, CvFormat.DEK_AAD_LEN))
            } catch (e: Exception) {
                throw IOException("cannot unwrap file key", e)
            }

            val payload = len - CvFormat.HEADER
            val per = (CvFormat.CHUNK + TAG_BYTES).toLong()
            val n = ((payload + per - 1) / per).toInt()
            val lastLen = (payload - (n - 1L) * per).toInt()
            if (n < 1 || lastLen < TAG_BYTES || lastLen > per) {
                Bytes.wipe(dek)
                throw IOException("bad chunk layout")
            }

            val metaLen = header[CvFormat.O_META_LEN].toInt() and 0xFF
            if (metaLen > CvFormat.META_MAX) {
                Bytes.wipe(dek)
                throw IOException("bad meta length")
            }
            val mime = String(header, CvFormat.O_META, metaLen, Charsets.US_ASCII)
            val hint = Bytes.getLong(header, CvFormat.O_PLAIN_SIZE)

            return CvFileReader(
                file = file,
                header = header,
                dek = dek,
                baseNonce = header.copyOfRange(CvFormat.O_BASE_NONCE, CvFormat.O_BASE_NONCE + 8),
                chunkCount = n,
                lastChunkLen = lastLen,
                mime = mime,
                plainSizeHint = hint
            )
        }
    }

    fun openStream(): InputStream = DecryptingStream()

    override fun close() {
        Bytes.wipe(dek)
    }

    private inner class DecryptingStream : InputStream() {

        private val fis = FileInputStream(file).also {
            it.channel.position(CvFormat.HEADER.toLong())
        }
        private var buf: ByteArray = EMPTY
        private var pos = 0
        private var counter = 0
        private var closed = false

        override fun read(): Int {
            if (!fill()) return -1
            return buf[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        override fun available(): Int = buf.size - pos

        override fun close() {
            if (!closed) {
                closed = true
                fis.close()
                buf = EMPTY
            }
        }

        /** 解密下一块；明文块为空（0 字节文件）时继续找下一块，直到没有块为止 */
        private fun fill(): Boolean {
            while (pos >= buf.size) {
                if (counter >= chunkCount) return false

                val last = counter == chunkCount - 1
                val need = if (last) lastChunkLen else CvFormat.CHUNK + TAG_BYTES
                val raw = ByteArray(need)

                var read = 0
                while (read < need) {
                    val n = fis.read(raw, read, need - read)
                    if (n < 0) throw IOException("truncated chunk")
                    read += n
                }

                // 统一异常类型：AEADBadTagException 不是 IOException，
                // 上层只需要 catch IOException 就能覆盖"被篡改 / 被截断 / 密钥不对"三种情况
                buf = try {
                    Aead.open(
                        dek,
                        CvFormat.chunkNonce(baseNonce, counter),
                        raw,
                        CvFormat.chunkAad(header, counter, last)
                    )
                } catch (e: Exception) {
                    throw IOException("chunk $counter authentication failed", e)
                }
                pos = 0
                counter++
            }
            return true
        }
    }
}
