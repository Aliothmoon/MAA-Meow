package com.aliothmoon.maameow.remote.worker

import com.aliothmoon.maameow.remote.CoreMount
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** worker_proto.h 的 Kotlin 镜像：常量值由 CoreWireContractTest 对齐，编码按小端（支持的 ABI 都是小端） */
internal object CoreWire {
    const val STATUS_OK = 0
    const val STATUS_BAD_REQUEST = -1
    const val STATUS_ORDER = -2
    const val STATUS_BUSY = -3
    const val STATUS_NO_INSTANCE = -4
    const val STATUS_NOT_FOUND = -5
    const val STATUS_FAILED = -6
    const val STATUS_TIMEOUT = -7
    const val STATUS_WORKER_GONE = -100

    const val SHUTDOWN = 3
    const val MOUNT_LAYERS = 5
    const val ATTACH_SHM = 6
    const val DETACH_SHM = 7
    const val SET_LOG_PRIORITY = 8
    const val SET_LOG_TZ_OFFSET = 9

    const val SET_USER_DIR = 100
    const val GET_VERSION = 101
    const val LOAD_RESOURCE = 102
    const val CREATE_INSTANCE = 103
    const val DESTROY_INSTANCE = 104
    const val HAS_INSTANCE = 105
    const val SET_INSTANCE_OPTION = 106
    const val ASYNC_CONNECT = 107
    const val SET_CONNECTION_EXTRAS = 108
    const val CONNECTED = 109
    const val APPEND_TASK = 110
    const val SET_TASK_PARAMS = 111
    const val GET_TASKS_LIST = 112
    const val START = 113
    const val STOP = 114
    const val RUNNING = 115

    const val INPUT_DOWN = 0
    const val INPUT_MOVE = 1
    const val INPUT_UP = 2

    class Writer {
        private val out = ByteArrayOutputStream()
        private val scratch = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)

        /** 随消息交出的 fd，payload 里记下标；只借用 */
        val fds = ArrayList<Int>()

        fun u8(v: Int) = apply { out.write(v and 0xFF) }

        fun i32(v: Int) = apply {
            scratch.clear()
            scratch.putInt(v)
            out.write(scratch.array(), 0, 4)
        }

        fun u64(v: Long) = apply {
            scratch.clear()
            scratch.putLong(v)
            out.write(scratch.array(), 0, 8)
        }

        fun bool(v: Boolean) = u8(if (v) 1 else 0)

        fun str(s: String) = apply {
            val b = s.toByteArray(Charsets.UTF_8)
            i32(b.size)
            out.write(b)
        }

        fun mount(m: CoreMount) = apply {
            val index = m.fd?.let {
                fds += it.fd
                fds.size - 1
            } ?: -1
            u8(m.kind).u8(m.role).i32(index).str(m.vpath).str(m.extraPath).u64(m.offset).u64(m.length)
        }

        fun bytes(): ByteArray = out.toByteArray()
    }

    class Reader(bytes: ByteArray, offset: Int = 0) {
        private val buf = ByteBuffer.wrap(bytes, offset, bytes.size - offset).order(ByteOrder.LITTLE_ENDIAN)
        var ok = true
            private set

        private fun has(n: Int): Boolean = (buf.remaining() >= n).also { if (!it) ok = false }

        fun i32(): Int = if (has(4)) buf.int else 0

        fun bool(): Boolean = if (has(1)) buf.get().toInt() != 0 else false

        fun str(): String {
            val len = i32()
            if (len < 0 || !has(len)) return ""
            val b = ByteArray(len)
            buf.get(b)
            return String(b, Charsets.UTF_8)
        }

        fun i32s(): IntArray {
            val n = i32()
            if (n < 0 || n > buf.remaining() / 4) {
                ok = false
                return IntArray(0)
            }
            return IntArray(n) { buf.int }
        }
    }

    /** WorkerHostLib.call 的返回：[status(i32)][payload] */
    class Reply(raw: ByteArray) {
        val status: Int = if (raw.size >= 4) ByteBuffer.wrap(raw, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int else STATUS_WORKER_GONE
        val payload = Reader(raw, minOf(4, raw.size))
        val isOk get() = status == STATUS_OK
    }
}
