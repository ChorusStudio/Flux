package top.mythcraft.flux.scene

import org.joml.Matrix4d
import org.joml.Matrix4dc
import org.joml.Quaterniond
import org.joml.Vector3d
import org.joml.Vector3dc

class FluxOrientation private constructor(private val value: Matrix4d) {
    internal fun compose(root: Matrix4d): Matrix4d = root.mul(value)

    companion object {
        val WORLD = FluxOrientation(Matrix4d())

        fun facing(up: Vector3dc, normal: Vector3dc): FluxOrientation {
            val cross = Vector3d(up).cross(normal).lengthSquared()
            require(cross.isFinite() && cross > 0.0) { "Invalid screen axes" }
            return of(Matrix4d().rotate(Quaterniond().lookAlong(Vector3d(normal).negate(), up).conjugate()))
        }

        fun of(matrix: Matrix4dc): FluxOrientation {
            val copy = Matrix4d(matrix)
            require(copy.isFinite && copy.isAffine && copy.m30() == 0.0 && copy.m31() == 0.0 && copy.m32() == 0.0) {
                "Orientation must be finite and linear. Use position or a local transform for translation."
            }
            return FluxOrientation(copy)
        }
    }
}
