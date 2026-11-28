package com.boxlog.app.recorder

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 列主序 4x4 矩阵运算，语义与 `android.opengl.Matrix` 完全一致。
 *
 * 之所以自己实现一份：`android.opengl.Matrix` 在 JVM 单测里只会返回默认值 0，
 * 矩阵有没有混进多余的翻转就无法用单测兜住。抽成纯逻辑后，
 * 「投影矩阵行列式必须为正」这类约束才真正守得住生产代码。
 *
 * 列主序布局：m[0..3] 为第 0 列，m[4..7] 为第 1 列，以此类推。
 */
object MatrixMath {

    fun identityM(m: FloatArray, offset: Int = 0) {
        for (i in 0 until 16) m[offset + i] = 0f
        m[offset + 0] = 1f
        m[offset + 5] = 1f
        m[offset + 10] = 1f
        m[offset + 15] = 1f
    }

    /** result = lhs * rhs（列主序，与 GL 的右乘语义一致） */
    fun multiplyMM(
        result: FloatArray,
        resultOffset: Int,
        lhs: FloatArray,
        lhsOffset: Int,
        rhs: FloatArray,
        rhsOffset: Int
    ) {
        for (c in 0 until 4) {
            val r0 = rhs[rhsOffset + c * 4 + 0]
            val r1 = rhs[rhsOffset + c * 4 + 1]
            val r2 = rhs[rhsOffset + c * 4 + 2]
            val r3 = rhs[rhsOffset + c * 4 + 3]
            for (r in 0 until 4) {
                result[resultOffset + c * 4 + r] =
                    lhs[lhsOffset + 0 * 4 + r] * r0 +
                        lhs[lhsOffset + 1 * 4 + r] * r1 +
                        lhs[lhsOffset + 2 * 4 + r] * r2 +
                        lhs[lhsOffset + 3 * 4 + r] * r3
            }
        }
    }

    /** 绕 (x,y,z) 旋转 degrees 度（右手定则），整体覆盖而非叠加 */
    fun setRotateM(
        m: FloatArray,
        offset: Int,
        degrees: Float,
        x: Float,
        y: Float,
        z: Float
    ) {
        identityM(m, offset)
        rotateM(m, offset, degrees, x, y, z)
    }

    /** 在当前矩阵上追加一次绕轴旋转（右乘） */
    fun rotateM(
        m: FloatArray,
        offset: Int,
        degrees: Float,
        x: Float,
        y: Float,
        z: Float
    ) {
        val rad = Math.toRadians(degrees.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()

        if (x == 1f && y == 0f && z == 0f) {
            m[offset + 5] = c
            m[offset + 6] = s
            m[offset + 9] = -s
            m[offset + 10] = c
        } else if (x == 0f && y == 1f && z == 0f) {
            m[offset + 0] = c
            m[offset + 2] = -s
            m[offset + 8] = s
            m[offset + 10] = c
        } else if (x == 0f && y == 0f && z == 1f) {
            m[offset + 0] = c
            m[offset + 1] = s
            m[offset + 4] = -s
            m[offset + 5] = c
        } else {
            val len = sqrt(x * x + y * y + z * z)
            if (len == 0f) return
            val nx = x / len
            val ny = y / len
            val nz = z / len
            val nc = 1f - c
            val tmp = FloatArray(16)
            tmp[0] = nx * nx * nc + c
            tmp[1] = ny * nx * nc + nz * s
            tmp[2] = nz * nx * nc - ny * s
            tmp[4] = nx * ny * nc - nz * s
            tmp[5] = ny * ny * nc + c
            tmp[6] = nz * ny * nc + nx * s
            tmp[8] = nx * nz * nc + ny * s
            tmp[9] = ny * nz * nc - nx * s
            tmp[10] = nz * nz * nc + c
            tmp[15] = 1f
            val copy = m.copyOf()
            multiplyMM(m, offset, copy, offset, tmp, 0)
        }
    }

    /** 在当前矩阵上追加平移（右乘） */
    fun translateM(m: FloatArray, offset: Int, x: Float, y: Float, z: Float) {
        for (c in 0 until 4) {
            m[offset + 12 + c] +=
                m[offset + c] * x + m[offset + 4 + c] * y + m[offset + 8 + c] * z
        }
    }

    /** 在当前矩阵上追加缩放（右乘） */
    fun scaleM(m: FloatArray, offset: Int, x: Float, y: Float, z: Float) {
        for (c in 0 until 4) {
            m[offset + c] *= x
            m[offset + 4 + c] *= y
            m[offset + 8 + c] *= z
        }
    }

    /** 等价于 gluLookAt：视线从 eye 看向 center，up 决定画面「上」的方向 */
    fun setLookAtM(
        m: FloatArray,
        offset: Int,
        eyeX: Float, eyeY: Float, eyeZ: Float,
        centerX: Float, centerY: Float, centerZ: Float,
        upX: Float, upY: Float, upZ: Float
    ) {
        var fx = centerX - eyeX
        var fy = centerY - eyeY
        var fz = centerZ - eyeZ
        val rlf = 1f / sqrt(fx * fx + fy * fy + fz * fz)
        fx *= rlf
        fy *= rlf
        fz *= rlf

        var sx = fy * upZ - fz * upY
        var sy = fz * upX - fx * upZ
        var sz = fx * upY - fy * upX
        val rls = 1f / sqrt(sx * sx + sy * sy + sz * sz)
        sx *= rls
        sy *= rls
        sz *= rls

        val ux = sy * fz - sz * fy
        val uy = sz * fx - sx * fz
        val uz = sx * fy - sy * fx

        m[offset + 0] = sx
        m[offset + 4] = sy
        m[offset + 8] = sz
        m[offset + 12] = 0f
        m[offset + 1] = ux
        m[offset + 5] = uy
        m[offset + 9] = uz
        m[offset + 13] = 0f
        m[offset + 2] = -fx
        m[offset + 6] = -fy
        m[offset + 10] = -fz
        m[offset + 14] = 0f
        m[offset + 3] = 0f
        m[offset + 7] = 0f
        m[offset + 11] = 0f
        m[offset + 15] = 1f

        m[offset + 12] = -(m[offset + 0] * eyeX + m[offset + 4] * eyeY + m[offset + 8] * eyeZ)
        m[offset + 13] = -(m[offset + 1] * eyeX + m[offset + 5] * eyeY + m[offset + 9] * eyeZ)
        m[offset + 14] = -(m[offset + 2] * eyeX + m[offset + 6] * eyeY + m[offset + 10] * eyeZ)
    }

    /**
     * 正交投影。
     *
     * 注意参数顺序与 `android.opengl.Matrix.orthoM` 一致：
     * `(left, right, bottom, top, near, far)`。
     * **`bottom` 必须小于 `top`**，否则 y 轴被反向，
     * 整个画面会被镜像（等价于 180° 旋转 + 左右翻转）。
     */
    fun orthoM(
        m: FloatArray,
        offset: Int,
        left: Float,
        right: Float,
        bottom: Float,
        top: Float,
        near: Float,
        far: Float
    ) {
        require(top > bottom) { "orthoM: top($top) 必须大于 bottom($bottom)，否则会引入垂直镜像" }
        require(right > left) { "orthoM: right($right) 必须大于 left($left)，否则会引入水平镜像" }
        require(far > near) { "orthoM: far($far) 必须大于 near($near)" }
        for (i in 0 until 16) m[offset + i] = 0f
        val rl = right - left
        val tb = top - bottom
        val fn = far - near
        m[offset + 0] = 2f / rl
        m[offset + 5] = 2f / tb
        m[offset + 10] = -2f / fn
        m[offset + 12] = -(right + left) / rl
        m[offset + 13] = -(top + bottom) / tb
        m[offset + 14] = -(far + near) / fn
        m[offset + 15] = 1f
    }

    /** 左上角 2x2 子阵的行列式；为负说明含有镜像/翻转 */
    fun determinant2x2(m: FloatArray, offset: Int = 0): Float =
        m[offset + 0] * m[offset + 5] - m[offset + 4] * m[offset + 1]
}
