package app.linkpoint.core.scene

/**
 * The Second Life avatar skeleton: the full 133-bone Bento table with hierarchy, rest pose
 * (pos/rot/scale/pivot/end, rotations in degrees) and aliases, plus the 26 collision volumes.
 * Generated from the official viewer's avatar_skeleton.xml (@ cc3888cf, avatar-kit capture) —
 * do not hand-edit the tables. The trunk's old 37-name list and its BACK collision volume are
 * gone: BACK is not in the official skeleton (verified against the file, per the AV-2 spec).
 */
data class Bone(
    val name: String, val parent: String?, val aliases: List<String>,
    val group: String, val support: String, val connected: Boolean,
    val pos: Vec3, val rot: Vec3, val scale: Vec3, val pivot: Vec3, val end: Vec3,
)

data class CollisionVolume(
    val name: String, val parentBone: String,
    val pos: Vec3, val rot: Vec3, val scale: Vec3, val end: Vec3,
)

object AvatarSkeleton {
    val BONE_TABLE: List<Bone> = listOf(
        Bone("mPelvis", null, listOf("hip", "avatar_mPelvis"), "Torso", "base", false, Vec3(0.0f, 0.0f, 1.067f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, 0.0f, 1.067015f), Vec3(0.0f, 0.0f, 0.084f)),
        Bone("mSpine1", "mPelvis", listOf("avatar_mSpine1"), "Spine", "extended", true, Vec3(0.0f, 0.0f, 0.084f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, 0.0f, 0.084073f), Vec3(0.0f, 0.0f, -0.084f)),
        Bone("mSpine2", "mSpine1", listOf("avatar_mSpine2"), "Spine", "extended", true, Vec3(0.0f, 0.0f, -0.084f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, 0.0f, -0.084073f), Vec3(0.0f, 0.0f, 0.084f)),
        Bone("mTorso", "mSpine2", listOf("abdomen", "avatar_mTorso"), "Torso", "base", true, Vec3(0.0f, 0.0f, 0.084f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, 0.0f, 0.084073f), Vec3(-0.015f, 0.0f, 0.205f)),
        Bone("mSpine3", "mTorso", listOf("avatar_mSpine3"), "Spine", "extended", true, Vec3(-0.015f, 0.0f, 0.205f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.015368f, 0.0f, 0.204877f), Vec3(0.015f, 0.0f, -0.205f)),
        Bone("mSpine4", "mSpine3", listOf("avatar_mSpine4"), "Spine", "extended", true, Vec3(0.015f, 0.0f, -0.205f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.015368f, 0.0f, -0.204877f), Vec3(-0.015f, 0.0f, 0.205f)),
        Bone("mChest", "mSpine4", listOf("chest", "avatar_mChest"), "Torso", "base", true, Vec3(-0.015f, 0.0f, 0.205f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.015368f, 0.0f, 0.204877f), Vec3(-0.01f, 0.0f, 0.25f)),
        Bone("mNeck", "mChest", listOf("neck", "avatar_mNeck"), "Torso", "base", true, Vec3(-0.01f, 0.0f, 0.251f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.009507f, 0.0f, 0.251108f), Vec3(0.0f, 0.0f, 0.077f)),
        Bone("mHead", "mNeck", listOf("head", "avatar_mHead"), "Torso", "base", true, Vec3(0.0f, -0.0f, 0.076f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, -0.0f, 0.07563f), Vec3(0.0f, 0.0f, 0.079f)),
        Bone("mSkull", "mHead", listOf("figureHair", "avatar_mSkull"), "Extra", "base", false, Vec3(0.0f, 0.0f, 0.079f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, 0.0f, 0.079f), Vec3(0.0f, 0.0f, 0.033f)),
        Bone("mEyeRight", "mHead", listOf("avatar_mEyeRight"), "Extra", "base", false, Vec3(0.098f, -0.036f, 0.079f), Vec3(0.0f, 0.0f, -0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.098466f, -0.036f, 0.079f), Vec3(0.025f, 0.0f, 0.0f)),
        Bone("mEyeLeft", "mHead", listOf("avatar_mEyeLeft"), "Extra", "base", false, Vec3(0.098f, 0.036f, 0.079f), Vec3(0.0f, -0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.098461f, 0.036f, 0.079f), Vec3(0.025f, 0.0f, 0.0f)),
        Bone("mFaceRoot", "mHead", listOf("avatar_mFaceRoot"), "Face", "extended", false, Vec3(0.025f, 0.0f, 0.045f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.025f, 0.0f, 0.045f), Vec3(0.02f, 0.0f, 0.0f)),
        Bone("mFaceEyeAltRight", "mFaceRoot", listOf("avatar_mFaceEyeAltRight"), "Face", "extended", false, Vec3(0.073f, -0.036f, 0.034f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.073466f, -0.036f, 0.03393f), Vec3(0.025f, 0.0f, 0.0f)),
        Bone("mFaceEyeAltLeft", "mFaceRoot", listOf("avatar_mFaceEyeAltLeft"), "Face", "extended", false, Vec3(0.073f, 0.036f, 0.034f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.073461f, 0.036f, 0.03393f), Vec3(0.025f, 0.0f, 0.0f)),
        Bone("mFaceForeheadLeft", "mFaceRoot", listOf("avatar_mFaceForeheadLeft"), "Face", "extended", false, Vec3(0.061f, 0.035f, 0.083f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.061f, 0.035f, 0.083f), Vec3(0.024f, 0.004f, 0.018f)),
        Bone("mFaceForeheadRight", "mFaceRoot", listOf("avatar_mFaceForeheadRight"), "Face", "extended", false, Vec3(0.061f, -0.035f, 0.083f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.061f, -0.035f, 0.083f), Vec3(0.024f, -0.004f, 0.018f)),
        Bone("mFaceEyebrowOuterLeft", "mFaceRoot", listOf("avatar_mFaceEyebrowOuterLeft"), "Eyes", "extended", false, Vec3(0.064f, 0.051f, 0.048f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.064f, 0.051f, 0.048f), Vec3(0.023f, 0.013f, 0.0f)),
        Bone("mFaceEyebrowCenterLeft", "mFaceRoot", listOf("avatar_mFaceEyebrowCenterLeft"), "Eyes", "extended", false, Vec3(0.07f, 0.043f, 0.056f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.07f, 0.043f, 0.056f), Vec3(0.027f, 0.0f, 0.0f)),
        Bone("mFaceEyebrowInnerLeft", "mFaceRoot", listOf("avatar_mFaceEyebrowInnerLeft"), "Eyes", "extended", false, Vec3(0.075f, 0.022f, 0.051f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.075f, 0.022f, 0.051f), Vec3(0.026f, 0.0f, 0.0f)),
        Bone("mFaceEyebrowOuterRight", "mFaceRoot", listOf("avatar_mFaceEyebrowOuterRight"), "Eyes", "extended", false, Vec3(0.064f, -0.051f, 0.048f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.064f, -0.051f, 0.048f), Vec3(0.023f, -0.013f, 0.0f)),
        Bone("mFaceEyebrowCenterRight", "mFaceRoot", listOf("avatar_mFaceEyebrowCenterRight"), "Eyes", "extended", false, Vec3(0.07f, -0.043f, 0.056f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.07f, -0.043f, 0.056f), Vec3(0.027f, 0.0f, 0.0f)),
        Bone("mFaceEyebrowInnerRight", "mFaceRoot", listOf("avatar_mFaceEyebrowInnerRight"), "Eyes", "extended", false, Vec3(0.075f, -0.022f, 0.051f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.075f, -0.022f, 0.051f), Vec3(0.026f, 0.0f, 0.0f)),
        Bone("mFaceEyeLidUpperLeft", "mFaceRoot", listOf("avatar_mFaceEyeLidUpperLeft"), "Eyes", "extended", false, Vec3(0.073f, 0.036f, 0.034f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.073f, 0.036f, 0.034f), Vec3(0.027f, 0.0f, 0.005f)),
        Bone("mFaceEyeLidLowerLeft", "mFaceRoot", listOf("avatar_mFaceEyeLidLowerLeft"), "Eyes", "extended", false, Vec3(0.073f, 0.036f, 0.034f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.073f, 0.036f, 0.034f), Vec3(0.024f, 0.0f, -0.007f)),
        Bone("mFaceEyeLidUpperRight", "mFaceRoot", listOf("avatar_mFaceEyeLidUpperRight"), "Eyes", "extended", false, Vec3(0.073f, -0.036f, 0.034f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.073f, -0.036f, 0.034f), Vec3(0.027f, 0.0f, 0.005f)),
        Bone("mFaceEyeLidLowerRight", "mFaceRoot", listOf("avatar_mFaceEyeLidLowerRight"), "Eyes", "extended", false, Vec3(0.073f, -0.036f, 0.034f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.073f, -0.036f, 0.034f), Vec3(0.024f, 0.0f, -0.007f)),
        Bone("mFaceEar1Left", "mFaceRoot", listOf("avatar_mFaceEar1Left"), "Ears", "extended", false, Vec3(0.0f, 0.08f, 0.002f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, 0.08f, 0.002f), Vec3(-0.019f, 0.018f, 0.025f)),
        Bone("mFaceEar2Left", "mFaceEar1Left", listOf("avatar_mFaceEar2Left"), "Ears", "extended", true, Vec3(-0.019f, 0.018f, 0.025f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.019f, 0.018f, 0.025f), Vec3(0.0f, 0.0f, 0.033f)),
        Bone("mFaceEar1Right", "mFaceRoot", listOf("avatar_mFaceEar1Right"), "Ears", "extended", false, Vec3(0.0f, -0.08f, 0.002f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, -0.08f, 0.002f), Vec3(-0.019f, -0.018f, 0.025f)),
        Bone("mFaceEar2Right", "mFaceEar1Right", listOf("avatar_mFaceEar2Right"), "Ears", "extended", true, Vec3(-0.019f, -0.018f, 0.025f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.019f, -0.018f, 0.025f), Vec3(0.0f, 0.0f, 0.033f)),
        Bone("mFaceNoseLeft", "mFaceRoot", listOf("avatar_mFaceNoseLeft"), "Face", "extended", false, Vec3(0.086f, 0.015f, -0.004f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.086f, 0.015f, -0.004f), Vec3(0.015f, 0.004f, 0.0f)),
        Bone("mFaceNoseCenter", "mFaceRoot", listOf("avatar_mFaceNoseCenter"), "Face", "extended", false, Vec3(0.102f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.102f, 0.0f, 0.0f), Vec3(0.025f, 0.0f, 0.0f)),
        Bone("mFaceNoseRight", "mFaceRoot", listOf("avatar_mFaceNoseRight"), "Face", "extended", false, Vec3(0.086f, -0.015f, -0.004f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.086f, -0.015f, -0.004f), Vec3(0.015f, -0.004f, 0.0f)),
        Bone("mFaceCheekLowerLeft", "mFaceRoot", listOf("avatar_mFaceCheekLowerLeft"), "Face", "extended", false, Vec3(0.05f, 0.034f, -0.031f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.05f, 0.034f, -0.031f), Vec3(0.013f, 0.03f, 0.0f)),
        Bone("mFaceCheekUpperLeft", "mFaceRoot", listOf("avatar_mFaceCheekUpperLeft"), "Face", "extended", false, Vec3(0.07f, 0.034f, -0.005f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.07f, 0.034f, -0.005f), Vec3(0.022f, 0.015f, 0.0f)),
        Bone("mFaceCheekLowerRight", "mFaceRoot", listOf("avatar_mFaceCheekLowerRight"), "Face", "extended", false, Vec3(0.05f, -0.034f, -0.031f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.05f, -0.034f, -0.031f), Vec3(0.013f, -0.03f, 0.0f)),
        Bone("mFaceCheekUpperRight", "mFaceRoot", listOf("avatar_mFaceCheekUpperRight"), "Face", "extended", false, Vec3(0.07f, -0.034f, -0.005f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.07f, -0.034f, -0.005f), Vec3(0.022f, -0.015f, 0.0f)),
        Bone("mFaceJaw", "mFaceRoot", listOf("avatar_mFaceJaw"), "Mouth", "extended", false, Vec3(-0.001f, 0.0f, -0.015f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.001f, 0.0f, -0.015f), Vec3(0.059f, 0.0f, -0.039f)),
        Bone("mFaceChin", "mFaceJaw", listOf("avatar_mFaceChin"), "Mouth", "extended", false, Vec3(0.074f, 0.0f, -0.054f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.074f, 0.0f, -0.054f), Vec3(0.021f, 0.0f, -0.018f)),
        Bone("mFaceTeethLower", "mFaceJaw", listOf("avatar_mFaceTeethLower"), "Mouth", "extended", false, Vec3(0.021f, 0.0f, -0.039f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.021f, 0.0f, -0.039f), Vec3(0.035f, 0.0f, 0.0f)),
        Bone("mFaceLipLowerLeft", "mFaceTeethLower", listOf("avatar_mFaceLipLowerLeft"), "Lips", "extended", false, Vec3(0.045f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.045f, 0.0f, 0.0f), Vec3(0.034f, 0.017f, 0.005f)),
        Bone("mFaceLipLowerRight", "mFaceTeethLower", listOf("avatar_mFaceLipLowerRight"), "Lips", "extended", false, Vec3(0.045f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.045f, 0.0f, 0.0f), Vec3(0.034f, -0.017f, 0.005f)),
        Bone("mFaceLipLowerCenter", "mFaceTeethLower", listOf("avatar_mFaceLipLowerCenter"), "Lips", "extended", false, Vec3(0.045f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.045f, 0.0f, 0.0f), Vec3(0.04f, 0.0f, 0.002f)),
        Bone("mFaceTongueBase", "mFaceTeethLower", listOf("avatar_mFaceTongueBase"), "Mouth", "extended", false, Vec3(0.039f, 0.0f, 0.005f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.039f, 0.0f, 0.005f), Vec3(0.022f, 0.0f, 0.007f)),
        Bone("mFaceTongueTip", "mFaceTongueBase", listOf("avatar_mFaceTongueTip"), "Mouth", "extended", true, Vec3(0.022f, 0.0f, 0.007f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.022f, 0.0f, 0.007f), Vec3(0.01f, 0.0f, 0.0f)),
        Bone("mFaceJawShaper", "mFaceRoot", listOf("avatar_mFaceJawShaper"), "Face", "extended", false, Vec3(0.0f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(-0.017f, 0.0f, 0.0f)),
        Bone("mFaceForeheadCenter", "mFaceRoot", listOf("avatar_mFaceForeheadCenter"), "Face", "extended", false, Vec3(0.069f, 0.0f, 0.065f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.069f, 0.0f, 0.065f), Vec3(0.036f, 0.0f, 0.0f)),
        Bone("mFaceNoseBase", "mFaceRoot", listOf("avatar_mFaceNoseBase"), "Nose", "extended", false, Vec3(0.094f, 0.0f, -0.016f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.094f, 0.0f, -0.016f), Vec3(0.014f, 0.0f, 0.0f)),
        Bone("mFaceTeethUpper", "mFaceRoot", listOf("avatar_mFaceTeethUpper"), "Mouth", "extended", false, Vec3(0.02f, 0.0f, -0.03f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.02f, 0.0f, -0.03f), Vec3(0.035f, 0.0f, 0.0f)),
        Bone("mFaceLipUpperLeft", "mFaceTeethUpper", listOf("avatar_mFaceLipUpperLeft"), "Lips", "extended", false, Vec3(0.045f, 0.0f, -0.003f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.045f, 0.0f, -0.003f), Vec3(0.041f, 0.015f, 0.0f)),
        Bone("mFaceLipUpperRight", "mFaceTeethUpper", listOf("avatar_mFaceLipUpperRight"), "Lips", "extended", false, Vec3(0.045f, 0.0f, -0.003f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.045f, 0.0f, -0.003f), Vec3(0.041f, -0.015f, 0.0f)),
        Bone("mFaceLipCornerLeft", "mFaceTeethUpper", listOf("avatar_mFaceLipCornerLeft"), "Lips", "extended", false, Vec3(0.028f, -0.019f, -0.01f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.028f, -0.019f, -0.01f), Vec3(0.045f, 0.051f, 0.0f)),
        Bone("mFaceLipCornerRight", "mFaceTeethUpper", listOf("avatar_mFaceLipCornerRight"), "Lips", "extended", false, Vec3(0.028f, 0.019f, -0.01f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.028f, 0.019f, -0.01f), Vec3(0.045f, -0.051f, 0.0f)),
        Bone("mFaceLipUpperCenter", "mFaceTeethUpper", listOf("avatar_mFaceLipUpperCenter"), "Lips", "extended", false, Vec3(0.045f, 0.0f, -0.003f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.045f, 0.0f, -0.003f), Vec3(0.043f, 0.0f, 0.002f)),
        Bone("mFaceEyecornerInnerLeft", "mFaceRoot", listOf("avatar_mFaceEyecornerInnerLeft"), "Face", "extended", false, Vec3(0.075f, 0.017f, 0.032f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.075f, 0.017f, 0.032f), Vec3(0.016f, 0.0f, 0.0f)),
        Bone("mFaceEyecornerInnerRight", "mFaceRoot", listOf("avatar_mFaceEyecornerInnerRight"), "Face", "extended", false, Vec3(0.075f, -0.017f, 0.032f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.075f, -0.017f, 0.032f), Vec3(0.016f, 0.0f, 0.0f)),
        Bone("mFaceNoseBridge", "mFaceRoot", listOf("avatar_mFaceNoseBridge"), "Nose", "extended", false, Vec3(0.091f, 0.0f, 0.02f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.091f, 0.0f, 0.02f), Vec3(0.015f, 0.0f, 0.008f)),
        Bone("mCollarLeft", "mChest", listOf("lCollar", "avatar_mCollarLeft"), "Arms", "base", false, Vec3(-0.021f, 0.085f, 0.165f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.020927f, 0.084665f, 0.165396f), Vec3(0.0f, 0.079f, 0.0f)),
        Bone("mShoulderLeft", "mCollarLeft", listOf("lShldr", "avatar_mShoulderLeft"), "Arms", "base", true, Vec3(0.0f, 0.079f, -0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, 0.079f, -0.0f), Vec3(0.0f, 0.247f, 0.0f)),
        Bone("mElbowLeft", "mShoulderLeft", listOf("lForeArm", "avatar_mElbowLeft"), "Arms", "base", true, Vec3(0.0f, 0.248f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, 0.248f, 0.0f), Vec3(0.0f, 0.205f, 0.0f)),
        Bone("mWristLeft", "mElbowLeft", listOf("lHand", "avatar_mWristLeft"), "Arms", "base", true, Vec3(-0.0f, 0.205f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.0f, 0.204846f, 0.0f), Vec3(0.0f, 0.06f, 0.0f)),
        Bone("mHandMiddle1Left", "mWristLeft", listOf("avatar_mHandMiddle1Left"), "Hand", "extended", false, Vec3(0.013f, 0.101f, 0.015f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.013f, 0.101f, 0.015f), Vec3(-0.001f, 0.04f, -0.006f)),
        Bone("mHandMiddle2Left", "mHandMiddle1Left", listOf("avatar_mHandMiddle2Left"), "Hand", "extended", true, Vec3(-0.001f, 0.04f, -0.006f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.001f, 0.04f, -0.006f), Vec3(-0.001f, 0.049f, -0.008f)),
        Bone("mHandMiddle3Left", "mHandMiddle2Left", listOf("avatar_mHandMiddle3Left"), "Hand", "extended", true, Vec3(-0.001f, 0.049f, -0.008f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.001f, 0.049f, -0.008f), Vec3(-0.002f, 0.033f, -0.006f)),
        Bone("mHandIndex1Left", "mWristLeft", listOf("avatar_mHandIndex1Left"), "Hand", "extended", false, Vec3(0.038f, 0.097f, 0.015f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.038f, 0.097f, 0.015f), Vec3(0.017f, 0.036f, -0.006f)),
        Bone("mHandIndex2Left", "mHandIndex1Left", listOf("avatar_mHandIndex2Left"), "Hand", "extended", true, Vec3(0.017f, 0.036f, -0.006f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.017f, 0.036f, -0.006f), Vec3(0.014f, 0.032f, -0.006f)),
        Bone("mHandIndex3Left", "mHandIndex2Left", listOf("avatar_mHandIndex3Left"), "Hand", "extended", true, Vec3(0.014f, 0.032f, -0.006f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.014f, 0.032f, -0.006f), Vec3(0.011f, 0.025f, -0.004f)),
        Bone("mHandRing1Left", "mWristLeft", listOf("avatar_mHandRing1Left"), "Hand", "extended", false, Vec3(-0.01f, 0.099f, 0.009f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.01f, 0.099f, 0.009f), Vec3(-0.013f, 0.038f, -0.008f)),
        Bone("mHandRing2Left", "mHandRing1Left", listOf("avatar_mHandRing2Left"), "Hand", "extended", true, Vec3(-0.013f, 0.038f, -0.008f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.013f, 0.038f, -0.008f), Vec3(-0.013f, 0.04f, -0.009f)),
        Bone("mHandRing3Left", "mHandRing2Left", listOf("avatar_mHandRing3Left"), "Hand", "extended", true, Vec3(-0.013f, 0.04f, -0.009f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.013f, 0.04f, -0.009f), Vec3(-0.01f, 0.028f, -0.006f)),
        Bone("mHandPinky1Left", "mWristLeft", listOf("avatar_mHandPinky1Left"), "Hand", "extended", false, Vec3(-0.031f, 0.095f, 0.003f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.031f, 0.095f, 0.003f), Vec3(-0.024f, 0.025f, -0.006f)),
        Bone("mHandPinky2Left", "mHandPinky1Left", listOf("avatar_mHandPinky2Left"), "Hand", "extended", true, Vec3(-0.024f, 0.025f, -0.006f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.024f, 0.025f, -0.006f), Vec3(-0.015f, 0.018f, -0.004f)),
        Bone("mHandPinky3Left", "mHandPinky2Left", listOf("avatar_mHandPinky3Left"), "Hand", "extended", true, Vec3(-0.015f, 0.018f, -0.004f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.015f, 0.018f, -0.004f), Vec3(-0.013f, 0.016f, -0.004f)),
        Bone("mHandThumb1Left", "mWristLeft", listOf("avatar_mHandThumb1Left"), "Hand", "extended", false, Vec3(0.031f, 0.026f, 0.004f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.031f, 0.026f, 0.004f), Vec3(0.028f, 0.032f, 0.0f)),
        Bone("mHandThumb2Left", "mHandThumb1Left", listOf("avatar_mHandThumb2Left"), "Hand", "extended", true, Vec3(0.028f, 0.032f, -0.001f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.028f, 0.032f, -0.001f), Vec3(0.023f, 0.031f, 0.0f)),
        Bone("mHandThumb3Left", "mHandThumb2Left", listOf("avatar_mHandThumb3Left"), "Hand", "extended", true, Vec3(0.023f, 0.031f, -0.001f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.023f, 0.031f, -0.001f), Vec3(0.015f, 0.025f, 0.0f)),
        Bone("mCollarRight", "mChest", listOf("rCollar", "avatar_mCollarRight"), "Arms", "base", false, Vec3(-0.021f, -0.085f, 0.165f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.020927f, -0.085f, 0.165396f), Vec3(0.0f, -0.079f, 0.0f)),
        Bone("mShoulderRight", "mCollarRight", listOf("rShldr", "avatar_mShoulderRight"), "Arms", "base", true, Vec3(0.0f, -0.079f, -0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, -0.079418f, -0.0f), Vec3(0.0f, -0.247f, 0.0f)),
        Bone("mElbowRight", "mShoulderRight", listOf("rForeArm", "avatar_mElbowRight"), "Arms", "base", true, Vec3(0.0f, -0.248f, -0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.0f, -0.248f, -0.0f), Vec3(0.0f, -0.205f, 0.0f)),
        Bone("mWristRight", "mElbowRight", listOf("rHand", "avatar_mWristRight"), "Arms", "base", true, Vec3(0.0f, -0.205f, -0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.0f, -0.205f, -0.0f), Vec3(0.0f, -0.06f, 0.0f)),
        Bone("mHandMiddle1Right", "mWristRight", listOf("avatar_mHandMiddle1Right"), "Hand", "extended", false, Vec3(0.013f, -0.101f, 0.015f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.013f, -0.101f, 0.015f), Vec3(-0.001f, -0.04f, -0.006f)),
        Bone("mHandMiddle2Right", "mHandMiddle1Right", listOf("avatar_mHandMiddle2Right"), "Hand", "extended", true, Vec3(-0.001f, -0.04f, -0.006f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.001f, -0.04f, -0.006f), Vec3(-0.001f, -0.049f, -0.008f)),
        Bone("mHandMiddle3Right", "mHandMiddle2Right", listOf("avatar_mHandMiddle3Right"), "Hand", "extended", true, Vec3(-0.001f, -0.049f, -0.008f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.001f, -0.049f, -0.008f), Vec3(-0.002f, -0.033f, -0.006f)),
        Bone("mHandIndex1Right", "mWristRight", listOf("avatar_mHandIndex1Right"), "Hand", "extended", false, Vec3(0.038f, -0.097f, 0.015f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.038f, -0.097f, 0.015f), Vec3(0.017f, -0.036f, -0.006f)),
        Bone("mHandIndex2Right", "mHandIndex1Right", listOf("avatar_mHandIndex2Right"), "Hand", "extended", true, Vec3(0.017f, -0.036f, -0.006f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.017f, -0.036f, -0.006f), Vec3(0.014f, -0.032f, -0.006f)),
        Bone("mHandIndex3Right", "mHandIndex2Right", listOf("avatar_mHandIndex3Right"), "Hand", "extended", true, Vec3(0.014f, -0.032f, -0.006f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.014f, -0.032f, -0.006f), Vec3(0.011f, -0.025f, -0.004f)),
        Bone("mHandRing1Right", "mWristRight", listOf("avatar_mHandRing1Right"), "Hand", "extended", false, Vec3(-0.01f, -0.099f, 0.009f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.01f, -0.099f, 0.009f), Vec3(-0.013f, -0.038f, -0.008f)),
        Bone("mHandRing2Right", "mHandRing1Right", listOf("avatar_mHandRing2Right"), "Hand", "extended", true, Vec3(-0.013f, -0.038f, -0.008f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.013f, -0.038f, -0.008f), Vec3(-0.013f, -0.04f, -0.009f)),
        Bone("mHandRing3Right", "mHandRing2Right", listOf("avatar_mHandRing3Right"), "Hand", "extended", true, Vec3(-0.013f, -0.04f, -0.009f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.013f, -0.04f, -0.009f), Vec3(-0.01f, -0.028f, -0.006f)),
        Bone("mHandPinky1Right", "mWristRight", listOf("avatar_mHandPinky1Right"), "Hand", "extended", false, Vec3(-0.031f, -0.095f, 0.003f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.031f, -0.095f, 0.003f), Vec3(-0.024f, -0.025f, -0.006f)),
        Bone("mHandPinky2Right", "mHandPinky1Right", listOf("avatar_mHandPinky2Right"), "Hand", "extended", true, Vec3(-0.024f, -0.025f, -0.006f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.024f, -0.025f, -0.006f), Vec3(-0.015f, -0.018f, -0.004f)),
        Bone("mHandPinky3Right", "mHandPinky2Right", listOf("avatar_mHandPinky3Right"), "Hand", "extended", true, Vec3(-0.015f, -0.018f, -0.004f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.015f, -0.018f, -0.004f), Vec3(-0.013f, -0.016f, -0.004f)),
        Bone("mHandThumb1Right", "mWristRight", listOf("avatar_mHandThumb1Right"), "Hand", "extended", false, Vec3(0.031f, -0.026f, 0.004f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.031f, -0.026f, 0.004f), Vec3(0.028f, -0.032f, 0.0f)),
        Bone("mHandThumb2Right", "mHandThumb1Right", listOf("avatar_mHandThumb2Right"), "Hand", "extended", true, Vec3(0.028f, -0.032f, -0.001f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.028f, -0.032f, -0.001f), Vec3(0.023f, -0.031f, 0.0f)),
        Bone("mHandThumb3Right", "mHandThumb2Right", listOf("avatar_mHandThumb3Right"), "Hand", "extended", true, Vec3(0.023f, -0.031f, -0.001f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.023f, -0.031f, -0.001f), Vec3(0.015f, -0.025f, 0.0f)),
        Bone("mWingsRoot", "mChest", listOf("avatar_mWingsRoot"), "Wing", "extended", false, Vec3(-0.014f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.014f, 0.0f, 0.0f), Vec3(-0.061f, 0.0f, 0.0f)),
        Bone("mWing1Left", "mWingsRoot", listOf("avatar_mWing1Left"), "Wing", "extended", false, Vec3(-0.099f, 0.105f, 0.181f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.099f, 0.105f, 0.181f), Vec3(-0.168f, 0.169f, 0.067f)),
        Bone("mWing2Left", "mWing1Left", listOf("avatar_mWing2Left"), "Wing", "extended", true, Vec3(-0.168f, 0.169f, 0.067f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.168f, 0.169f, 0.067f), Vec3(-0.181f, 0.183f, 0.0f)),
        Bone("mWing3Left", "mWing2Left", listOf("avatar_mWing3Left"), "Wing", "extended", true, Vec3(-0.181f, 0.183f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.181f, 0.183f, 0.0f), Vec3(-0.171f, 0.173f, 0.0f)),
        Bone("mWing4Left", "mWing3Left", listOf("avatar_mWing4Left"), "Wing", "extended", true, Vec3(-0.171f, 0.173f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.171f, 0.173f, 0.0f), Vec3(-0.146f, 0.132f, 0.0f)),
        Bone("mWing4FanLeft", "mWing3Left", listOf("avatar_mWing4FanLeft"), "Wing", "extended", true, Vec3(-0.171f, 0.173f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.171f, 0.173f, 0.0f), Vec3(-0.068f, 0.062f, -0.159f)),
        Bone("mWing1Right", "mWingsRoot", listOf("avatar_mWing1Right"), "Wing", "extended", false, Vec3(-0.099f, -0.105f, 0.181f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.099f, -0.105f, 0.181f), Vec3(-0.168f, -0.169f, 0.067f)),
        Bone("mWing2Right", "mWing1Right", listOf("avatar_mWing2Right"), "Wing", "extended", true, Vec3(-0.168f, -0.169f, 0.067f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.168f, -0.169f, 0.067f), Vec3(-0.181f, -0.183f, 0.0f)),
        Bone("mWing3Right", "mWing2Right", listOf("avatar_mWing3Right"), "Wing", "extended", true, Vec3(-0.181f, -0.183f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.181f, -0.183f, 0.0f), Vec3(-0.171f, -0.173f, 0.0f)),
        Bone("mWing4Right", "mWing3Right", listOf("avatar_mWing4Right"), "Wing", "extended", true, Vec3(-0.171f, -0.173f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.171f, -0.173f, 0.0f), Vec3(-0.146f, -0.132f, 0.0f)),
        Bone("mWing4FanRight", "mWing3Right", listOf("avatar_mWing4FanRight"), "Wing", "extended", true, Vec3(-0.171f, -0.173f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.171f, -0.173f, 0.0f), Vec3(-0.068f, -0.062f, -0.159f)),
        Bone("mHipRight", "mPelvis", listOf("rThigh", "avatar_mHipRight"), "Legs", "base", false, Vec3(0.034f, -0.129f, -0.041f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.03362f, -0.128806f, -0.041086f), Vec3(-0.001f, 0.049f, -0.491f)),
        Bone("mKneeRight", "mHipRight", listOf("rShin", "avatar_mKneeRight"), "Legs", "base", true, Vec3(-0.001f, 0.049f, -0.491f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.00078f, 0.048635f, -0.490922f), Vec3(-0.029f, 0.0f, -0.469f)),
        Bone("mAnkleRight", "mKneeRight", listOf("rFoot", "avatar_mAnkleRight"), "Legs", "base", true, Vec3(-0.029f, 0.0f, -0.468f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.028869f, 0.0f, -0.468494f), Vec3(0.112f, 0.0f, -0.061f)),
        Bone("mFootRight", "mAnkleRight", listOf("avatar_mFootRight"), "Extra", "base", true, Vec3(0.112f, -0.0f, -0.061f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.111956f, -0.0f, -0.060637f), Vec3(0.105f, -0.01f, 0.0f)),
        Bone("mToeRight", "mFootRight", listOf("avatar_mToeRight"), "Extra", "base", false, Vec3(0.109f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.105399f, -0.010408f, -0.000104f), Vec3(0.02f, 0.0f, 0.0f)),
        Bone("mHipLeft", "mPelvis", listOf("lThigh", "avatar_mHipLeft"), "Legs", "base", false, Vec3(0.034f, 0.127f, -0.041f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.033757f, 0.126765f, -0.040998f), Vec3(-0.001f, -0.046f, -0.491f)),
        Bone("mKneeLeft", "mHipLeft", listOf("lShin", "avatar_mKneeLeft"), "Legs", "base", true, Vec3(-0.001f, -0.046f, -0.491f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.000887f, -0.045568f, -0.491053f), Vec3(-0.029f, 0.001f, -0.469f)),
        Bone("mAnkleLeft", "mKneeLeft", listOf("lFoot", "avatar_mAnkleLeft"), "Legs", "base", true, Vec3(-0.029f, 0.001f, -0.468f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.028887f, 0.001378f, -0.468449f), Vec3(0.112f, 0.0f, -0.061f)),
        Bone("mFootLeft", "mAnkleLeft", listOf("avatar_mFootLeft"), "Extra", "base", true, Vec3(0.112f, -0.0f, -0.061f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.111956f, -0.0f, -0.06062f), Vec3(0.105f, 0.008f, 0.001f)),
        Bone("mToeLeft", "mFootLeft", listOf("avatar_mToeLeft"), "Extra", "base", false, Vec3(0.109f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.105387f, 0.00827f, 0.000871f), Vec3(0.02f, 0.0f, 0.0f)),
        Bone("mTail1", "mPelvis", listOf("avatar_mTail1"), "Tail", "extended", false, Vec3(-0.116f, 0.0f, 0.047f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.116f, 0.0f, 0.047f), Vec3(-0.197f, 0.0f, 0.0f)),
        Bone("mTail2", "mTail1", listOf("avatar_mTail2"), "Tail", "extended", true, Vec3(-0.197f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.197f, 0.0f, 0.0f), Vec3(-0.168f, 0.0f, 0.0f)),
        Bone("mTail3", "mTail2", listOf("avatar_mTail3"), "Tail", "extended", true, Vec3(-0.168f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.168f, 0.0f, 0.0f), Vec3(-0.142f, 0.0f, 0.0f)),
        Bone("mTail4", "mTail3", listOf("avatar_mTail4"), "Tail", "extended", true, Vec3(-0.142f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.142f, 0.0f, 0.0f), Vec3(-0.112f, 0.0f, 0.0f)),
        Bone("mTail5", "mTail4", listOf("avatar_mTail5"), "Tail", "extended", true, Vec3(-0.112f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.112f, 0.0f, 0.0f), Vec3(-0.094f, 0.0f, 0.0f)),
        Bone("mTail6", "mTail5", listOf("avatar_mTail6"), "Tail", "extended", true, Vec3(-0.094f, 0.0f, 0.0f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.094f, 0.0f, 0.0f), Vec3(-0.089f, 0.0f, 0.0f)),
        Bone("mGroin", "mPelvis", listOf("avatar_mGroin"), "Groin", "extended", false, Vec3(0.064f, 0.0f, -0.097f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.064f, 0.0f, -0.097f), Vec3(0.004f, 0.0f, -0.066f)),
        Bone("mHindLimbsRoot", "mPelvis", listOf("avatar_mHindLimbsRoot"), "Limb", "extended", false, Vec3(-0.2f, 0.0f, 0.084f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.2f, 0.0f, 0.084f), Vec3(-0.204f, 0.0f, 0.0f)),
        Bone("mHindLimb1Left", "mHindLimbsRoot", listOf("avatar_mHindLimb1Left"), "Limb", "extended", false, Vec3(-0.204f, 0.129f, -0.125f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.204f, 0.129f, -0.125f), Vec3(0.002f, -0.046f, -0.491f)),
        Bone("mHindLimb2Left", "mHindLimb1Left", listOf("avatar_mHindLimb2Left"), "Limb", "extended", true, Vec3(0.002f, -0.046f, -0.491f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.002f, -0.046f, -0.491f), Vec3(-0.03f, -0.003f, -0.468f)),
        Bone("mHindLimb3Left", "mHindLimb2Left", listOf("avatar_mHindLimb3Left"), "Limb", "extended", true, Vec3(-0.03f, -0.003f, -0.468f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.03f, -0.003f, -0.468f), Vec3(0.112f, 0.0f, -0.061f)),
        Bone("mHindLimb4Left", "mHindLimb3Left", listOf("avatar_mHindLimb4Left"), "Limb", "extended", true, Vec3(0.112f, 0.0f, -0.061f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.112f, 0.0f, -0.061f), Vec3(0.105f, 0.008f, 0.0f)),
        Bone("mHindLimb1Right", "mHindLimbsRoot", listOf("avatar_mHindLimb1Right"), "Limb", "extended", false, Vec3(-0.204f, -0.129f, -0.125f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.204f, -0.129f, -0.125f), Vec3(0.002f, 0.046f, -0.491f)),
        Bone("mHindLimb2Right", "mHindLimb1Right", listOf("avatar_mHindLimb2Right"), "Limb", "extended", true, Vec3(0.002f, 0.046f, -0.491f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.002f, 0.046f, -0.491f), Vec3(-0.03f, 0.003f, -0.468f)),
        Bone("mHindLimb3Right", "mHindLimb2Right", listOf("avatar_mHindLimb3Right"), "Limb", "extended", true, Vec3(-0.03f, 0.003f, -0.468f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(-0.03f, 0.003f, -0.468f), Vec3(0.112f, 0.0f, -0.061f)),
        Bone("mHindLimb4Right", "mHindLimb3Right", listOf("avatar_mHindLimb4Right"), "Limb", "extended", true, Vec3(0.112f, 0.0f, -0.061f), Vec3(0.0f, 0.0f, 0.0f), Vec3(1.0f, 1.0f, 1.0f), Vec3(0.112f, 0.0f, -0.061f), Vec3(0.105f, -0.008f, 0.0f)),
    )

    val COLLISION_VOLUME_TABLE: List<CollisionVolume> = listOf(
        CollisionVolume("PELVIS", "mPelvis", Vec3(-0.01f, 0.0f, -0.02f), Vec3(0.0f, 8.0f, 0.0f), Vec3(0.12f, 0.16f, 0.17f), Vec3(0.03f, 0.0f, 0.095f)),
        CollisionVolume("BUTT", "mPelvis", Vec3(-0.06f, 0.0f, -0.1f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.1f, 0.1f, 0.1f), Vec3(-0.1f, 0.0f, 0.0f)),
        CollisionVolume("BELLY", "mTorso", Vec3(0.028f, 0.0f, 0.04f), Vec3(0.0f, 8.0f, 0.0f), Vec3(0.09f, 0.13f, 0.15f), Vec3(0.028f, 0.0f, 0.094f)),
        CollisionVolume("LEFT_HANDLE", "mTorso", Vec3(0.0f, 0.1f, 0.058f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.05f, 0.05f, 0.05f), Vec3(0.0f, 0.1f, 0.0f)),
        CollisionVolume("RIGHT_HANDLE", "mTorso", Vec3(0.0f, -0.1f, 0.058f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.05f, 0.05f, 0.05f), Vec3(0.0f, -0.1f, 0.0f)),
        CollisionVolume("LOWER_BACK", "mTorso", Vec3(0.0f, 0.0f, 0.023f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.09f, 0.13f, 0.15f), Vec3(-0.1f, 0.0f, 0.0f)),
        CollisionVolume("CHEST", "mChest", Vec3(0.028f, 0.0f, 0.07f), Vec3(0.0f, -10.0f, 0.0f), Vec3(0.11f, 0.15f, 0.2f), Vec3(-0.096f, 0.0f, 0.152f)),
        CollisionVolume("LEFT_PEC", "mChest", Vec3(0.119f, 0.082f, 0.042f), Vec3(0.0f, 4.29f, 0.0f), Vec3(0.05f, 0.05f, 0.05f), Vec3(0.08f, 0.0f, -0.006f)),
        CollisionVolume("RIGHT_PEC", "mChest", Vec3(0.119f, -0.082f, 0.042f), Vec3(0.0f, 4.29f, 0.0f), Vec3(0.05f, 0.05f, 0.05f), Vec3(0.08f, 0.0f, -0.006f)),
        CollisionVolume("UPPER_BACK", "mChest", Vec3(0.0f, 0.0f, 0.017f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.09f, 0.13f, 0.15f), Vec3(-0.1f, 0.0f, 0.0f)),
        CollisionVolume("NECK", "mNeck", Vec3(0.0f, 0.0f, 0.02f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.05f, 0.06f, 0.08f), Vec3(0.0f, 0.0f, 0.08f)),
        CollisionVolume("HEAD", "mHead", Vec3(0.02f, 0.0f, 0.07f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.11f, 0.09f, 0.12f), Vec3(0.0f, 0.0f, 0.1f)),
        CollisionVolume("L_CLAVICLE", "mCollarLeft", Vec3(0.02f, 0.0f, 0.02f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.07f, 0.14f, 0.05f), Vec3(0.0f, 0.1f, 0.0f)),
        CollisionVolume("L_UPPER_ARM", "mShoulderLeft", Vec3(0.0f, 0.12f, 0.01f), Vec3(-5.0f, 0.0f, 0.0f), Vec3(0.05f, 0.17f, 0.05f), Vec3(0.0f, 0.13f, -0.003f)),
        CollisionVolume("L_LOWER_ARM", "mElbowLeft", Vec3(0.0f, 0.1f, 0.0f), Vec3(-3.0f, 0.0f, 0.0f), Vec3(0.04f, 0.14f, 0.04f), Vec3(0.0f, 0.1f, -0.001f)),
        CollisionVolume("L_HAND", "mWristLeft", Vec3(0.01f, 0.05f, 0.0f), Vec3(-3.0f, 0.0f, -10.0f), Vec3(0.05f, 0.08f, 0.03f), Vec3(0.005f, 0.049f, -0.001f)),
        CollisionVolume("R_CLAVICLE", "mCollarRight", Vec3(0.02f, 0.0f, 0.02f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.07f, 0.14f, 0.05f), Vec3(0.0f, -0.1f, 0.0f)),
        CollisionVolume("R_UPPER_ARM", "mShoulderRight", Vec3(0.0f, -0.12f, 0.01f), Vec3(5.0f, 0.0f, 0.0f), Vec3(0.05f, 0.17f, 0.05f), Vec3(0.0f, -0.13f, -0.003f)),
        CollisionVolume("R_LOWER_ARM", "mElbowRight", Vec3(0.0f, -0.1f, 0.0f), Vec3(3.0f, 0.0f, 0.0f), Vec3(0.04f, 0.14f, 0.04f), Vec3(0.0f, -0.1f, -0.001f)),
        CollisionVolume("R_HAND", "mWristRight", Vec3(0.01f, -0.05f, 0.0f), Vec3(3.0f, 0.0f, 10.0f), Vec3(0.05f, 0.08f, 0.03f), Vec3(0.005f, -0.049f, -0.001f)),
        CollisionVolume("R_UPPER_LEG", "mHipRight", Vec3(-0.02f, 0.05f, -0.22f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.09f, 0.09f, 0.32f), Vec3(0.0f, 0.0f, -0.2f)),
        CollisionVolume("R_LOWER_LEG", "mKneeRight", Vec3(-0.02f, 0.0f, -0.2f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.06f, 0.06f, 0.25f), Vec3(-0.01f, 0.0f, -0.15f)),
        CollisionVolume("R_FOOT", "mAnkleRight", Vec3(0.077f, 0.0f, -0.041f), Vec3(0.0f, 10.0f, 0.0f), Vec3(0.13f, 0.05f, 0.05f), Vec3(0.089f, 0.0f, -0.026f)),
        CollisionVolume("L_UPPER_LEG", "mHipLeft", Vec3(-0.02f, -0.05f, -0.22f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.09f, 0.09f, 0.32f), Vec3(0.0f, 0.0f, -0.2f)),
        CollisionVolume("L_LOWER_LEG", "mKneeLeft", Vec3(-0.02f, 0.0f, -0.2f), Vec3(0.0f, 0.0f, 0.0f), Vec3(0.06f, 0.06f, 0.25f), Vec3(-0.01f, 0.0f, -0.15f)),
        CollisionVolume("L_FOOT", "mAnkleLeft", Vec3(0.077f, 0.0f, -0.041f), Vec3(0.0f, 10.0f, 0.0f), Vec3(0.13f, 0.05f, 0.05f), Vec3(0.089f, 0.0f, -0.026f)),
    )

    val BONE_NAMES: Set<String> = BONE_TABLE.map { it.name }.toSet()
    val COLLISION_VOLUME_NAMES: Set<String> = COLLISION_VOLUME_TABLE.map { it.name }.toSet()

    private val byName: Map<String, Bone> = BONE_TABLE.associateBy { it.name }
    private val byAlias: Map<String, Bone> = BONE_TABLE.flatMap { b -> b.aliases.map { it to b } }.toMap()
    private val volumesByName: Map<String, CollisionVolume> = COLLISION_VOLUME_TABLE.associateBy { it.name }

    fun bone(name: String): Bone? = byName[name]

    /** Resolve a joint name or one of its aliases ("hip", "avatar_mPelvis", ...) to the canonical bone. */
    fun boneResolvingAlias(name: String): Bone? = byName[name] ?: byAlias[name]

    fun collisionVolume(name: String): CollisionVolume? = volumesByName[name]

    fun childrenOf(name: String): List<Bone> = BONE_TABLE.filter { it.parent == name }

    fun isKnown(name: String) = name in BONE_NAMES || name in COLLISION_VOLUME_NAMES
}
