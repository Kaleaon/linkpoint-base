package app.linkpoint.core.scene

/**
 * One transmitted visual param: a row of the viewer's param index map (avatar_lad.xml order is
 * NOT wire order — the wire walks ascending numeric ID). [defaultWeight] is the viewer's rule:
 * `value_default` when the LAD carries one, else 0.0 (never value_min).
 */
data class VisualParam(
    val wireIndex: Int, val id: Int, val name: String, val group: Int, val wearable: String?,
    val minWeight: Float, val maxWeight: Float, val defaultWeight: Float,
)

/**
 * The 253 visual params an AvatarAppearance message carries, in wire order: group 0
 * (tweakable, 249 unique IDs) + group 3 (transmit-not-tweakable, 4), deduped, with the
 * shared='1' twin of id 664 (Pop_Eye) excluded — it is chained onto the primary and never
 * occupies its own byte (wire index 114, primary range -1.3..1.3). Generated from
 * avatar-kit/lad-wearables/avatar-visual-param-wire-order.json (official LAD, release tag);
 * do not hand-edit. Count/order verified in the kit's Session-45 verification doc.
 */
object VisualParams {
    const val TRANSMITTED_COUNT: Int = 253

    val TRANSMITTED: List<VisualParam> = listOf(
        VisualParam(0, 1, "Big_Brow", 0, "shape", -0.3f, 2.0f, 0.0f),
        VisualParam(1, 2, "Nose_Big_Out", 0, "shape", -0.8f, 2.5f, 0.0f),
        VisualParam(2, 4, "Broad_Nostrils", 0, "shape", -0.5f, 1.0f, 0.0f),
        VisualParam(3, 5, "Cleft_Chin", 0, "shape", -0.1f, 1.0f, 0.0f),
        VisualParam(4, 6, "Bulbous_Nose_Tip", 0, "shape", -0.3f, 1.0f, 0.0f),
        VisualParam(5, 7, "Weak_Chin", 0, "shape", -0.5f, 0.5f, 0.0f),
        VisualParam(6, 8, "Double_Chin", 0, "shape", -0.5f, 1.5f, 0.0f),
        VisualParam(7, 10, "Sunken_Cheeks", 0, "shape", -1.5f, 3.0f, 0.0f),
        VisualParam(8, 11, "Noble_Nose_Bridge", 0, "shape", -0.5f, 1.5f, 0.0f),
        VisualParam(9, 12, "Jowls", 0, "shape", -0.5f, 2.5f, 0.0f),
        VisualParam(10, 13, "Cleft_Chin_Upper", 0, "shape", 0.0f, 1.5f, 0.0f),
        VisualParam(11, 14, "High_Cheek_Bones", 0, "shape", -0.5f, 1.0f, 0.0f),
        VisualParam(12, 15, "Ears_Out", 0, "shape", -0.5f, 1.5f, 0.0f),
        VisualParam(13, 16, "Pointy_Eyebrows", 0, "hair", -0.5f, 3.0f, 0.0f),
        VisualParam(14, 17, "Square_Jaw", 0, "shape", -0.5f, 1.0f, 0.0f),
        VisualParam(15, 18, "Puffy_Upper_Cheeks", 0, "shape", -1.5f, 2.5f, 0.0f),
        VisualParam(16, 19, "Upturned_Nose_Tip", 0, "shape", -1.5f, 1.0f, 0.0f),
        VisualParam(17, 20, "Bulbous_Nose", 0, "shape", -0.5f, 1.5f, 0.0f),
        VisualParam(18, 21, "Upper_Eyelid_Fold", 0, "shape", -0.2f, 1.3f, 0.0f),
        VisualParam(19, 22, "Attached_Earlobes", 0, "shape", 0.0f, 1.0f, 0.0f),
        VisualParam(20, 23, "Baggy_Eyes", 0, "shape", -0.5f, 1.5f, 0.0f),
        VisualParam(21, 24, "Wide_Eyes", 0, "shape", -1.5f, 2.0f, 0.0f),
        VisualParam(22, 25, "Wide_Lip_Cleft", 0, "shape", -0.8f, 1.5f, 0.0f),
        VisualParam(23, 27, "Wide_Nose_Bridge", 0, "shape", -1.3f, 1.2f, 0.0f),
        VisualParam(24, 31, "Arced_Eyebrows", 0, "hair", 0.0f, 2.0f, 0.5f),
        VisualParam(25, 33, "Height", 0, "shape", -2.3f, 2.0f, 0.0f),
        VisualParam(26, 34, "Thickness", 0, "shape", -0.7f, 1.5f, 0.0f),
        VisualParam(27, 35, "Big_Ears", 0, "shape", -1.0f, 2.0f, 0.0f),
        VisualParam(28, 36, "Shoulders", 0, "shape", -1.8f, 1.4f, -0.5f),
        VisualParam(29, 37, "Hip Width", 0, "shape", -3.2f, 2.8f, 0.0f),
        VisualParam(30, 38, "Torso Length", 0, "shape", -1.0f, 1.0f, 0.0f),
        VisualParam(31, 80, "male", 0, "shape", 0.0f, 1.0f, 0.0f),
        VisualParam(32, 93, "Glove Length", 0, "gloves", 0.01f, 1.0f, 0.8f),
        VisualParam(33, 98, "Eye Lightness", 0, "eyes", 0.0f, 1.0f, 0.0f),
        VisualParam(34, 99, "Eye Color", 0, "eyes", 0.0f, 1.0f, 0.0f),
        VisualParam(35, 105, "Breast Size", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(36, 108, "Rainbow Color", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(37, 110, "Red Skin", 0, "skin", 0.0f, 0.1f, 0.0f),
        VisualParam(38, 111, "Pigment", 0, "skin", 0.0f, 1.0f, 0.5f),
        VisualParam(39, 112, "Rainbow Color", 0, "hair", 0.0f, 1.0f, 0.0f),
        VisualParam(40, 113, "Red Hair", 0, "hair", 0.0f, 1.0f, 0.0f),
        VisualParam(41, 114, "Blonde Hair", 0, "hair", 0.0f, 1.0f, 0.5f),
        VisualParam(42, 115, "White Hair", 0, "hair", 0.0f, 1.0f, 0.0f),
        VisualParam(43, 116, "Rosy Complexion", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(44, 117, "Lip Pinkness", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(45, 119, "Eyebrow Size", 0, "hair", 0.0f, 1.0f, 0.5f),
        VisualParam(46, 130, "Front Fringe", 0, "hair", 0.0f, 1.0f, 0.45f),
        VisualParam(47, 131, "Side Fringe", 0, "hair", 0.0f, 1.0f, 0.5f),
        VisualParam(48, 132, "Back Fringe", 0, "hair", 0.0f, 1.0f, 0.39f),
        VisualParam(49, 133, "Hair Front", 0, "hair", 0.0f, 1.0f, 0.25f),
        VisualParam(50, 134, "Hair Sides", 0, "hair", 0.0f, 1.0f, 0.5f),
        VisualParam(51, 135, "Hair Back", 0, "hair", 0.0f, 1.0f, 0.55f),
        VisualParam(52, 136, "Hair Sweep", 0, "hair", 0.0f, 1.0f, 0.5f),
        VisualParam(53, 137, "Hair Tilt", 0, "hair", 0.0f, 1.0f, 0.5f),
        VisualParam(54, 140, "Hair_Part_Middle", 0, "hair", 0.0f, 2.0f, 0.0f),
        VisualParam(55, 141, "Hair_Part_Right", 0, "hair", 0.0f, 2.0f, 0.0f),
        VisualParam(56, 142, "Hair_Part_Left", 0, "hair", 0.0f, 2.0f, 0.0f),
        VisualParam(57, 143, "Hair_Sides_Full", 0, "hair", -4.0f, 1.5f, 0.125f),
        VisualParam(58, 150, "Body Definition", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(59, 155, "Lip Width", 0, "shape", -0.9f, 1.3f, 0.0f),
        VisualParam(60, 157, "Belly Size", 0, "shape", 0.0f, 1.0f, 0.0f),
        VisualParam(61, 162, "Facial Definition", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(62, 163, "Wrinkles", 3, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(63, 165, "Freckles", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(64, 166, "Sideburns", 0, "hair", 0.0f, 1.0f, 0.0f),
        VisualParam(65, 167, "Moustache", 0, "hair", 0.0f, 1.0f, 0.0f),
        VisualParam(66, 168, "Soulpatch", 0, "hair", 0.0f, 1.0f, 0.0f),
        VisualParam(67, 169, "Chin Curtains", 0, "hair", 0.0f, 1.0f, 0.0f),
        VisualParam(68, 177, "Hair_Rumpled", 0, "hair", 0.0f, 1.0f, 0.0f),
        VisualParam(69, 181, "Hair_Big_Front", 0, "hair", -1.0f, 1.0f, 0.14f),
        VisualParam(70, 182, "Hair_Big_Top", 0, "hair", -1.0f, 1.0f, 0.7f),
        VisualParam(71, 183, "Hair_Big_Back", 0, "hair", -1.0f, 1.0f, 0.05f),
        VisualParam(72, 184, "Hair_Spiked", 0, "hair", 0.0f, 1.0f, 0.0f),
        VisualParam(73, 185, "Deep_Chin", 0, "shape", -1.0f, 1.0f, 0.0f),
        VisualParam(74, 192, "Bangs_Part_Middle", 0, "hair", 0.0f, 1.0f, 0.0f),
        VisualParam(75, 193, "Head Shape", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(76, 196, "Eye Spacing", 0, "shape", -2.0f, 1.0f, 0.0f),
        VisualParam(77, 198, "Heel Height", 0, "shoes", 0.0f, 1.0f, 0.0f),
        VisualParam(78, 503, "Platform Height", 0, "shoes", 0.0f, 1.0f, 0.0f),
        VisualParam(79, 505, "Lip Thickness", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(80, 506, "Mouth_Height", 0, "shape", -2.0f, 2.0f, 0.0f),
        VisualParam(81, 507, "Breast_Gravity", 0, "shape", -1.5f, 2.0f, 0.0f),
        VisualParam(82, 508, "Shoe_Platform_Width", 0, "shoes", -1.0f, 2.0f, 0.0f),
        VisualParam(83, 513, "Heel Shape", 0, "shoes", 0.0f, 1.0f, 0.5f),
        VisualParam(84, 514, "Toe Shape", 0, "shoes", 0.0f, 1.0f, 0.5f),
        VisualParam(85, 515, "Foot_Size", 0, "shape", -1.0f, 3.0f, 0.0f),
        VisualParam(86, 517, "Wide_Nose", 0, "shape", -0.5f, 1.0f, 0.0f),
        VisualParam(87, 518, "Eyelashes_Long", 0, "shape", -0.3f, 1.5f, 0.0f),
        VisualParam(88, 603, "Sleeve Length", 0, "undershirt", 0.01f, 1.0f, 0.4f),
        VisualParam(89, 604, "Bottom", 0, "undershirt", 0.0f, 1.0f, 0.85f),
        VisualParam(90, 605, "Collar Front", 0, "undershirt", 0.0f, 1.0f, 0.84f),
        VisualParam(91, 606, "Sleeve Length", 0, "jacket", 0.0f, 1.0f, 0.8f),
        VisualParam(92, 607, "Collar Front", 0, "jacket", 0.0f, 1.0f, 0.8f),
        VisualParam(93, 608, "bottom length lower", 0, "jacket", 0.0f, 1.0f, 0.8f),
        VisualParam(94, 609, "open jacket", 0, "jacket", 0.0f, 1.0f, 0.2f),
        VisualParam(95, 616, "Shoe Height", 0, "shoes", 0.0f, 1.0f, 0.1f),
        VisualParam(96, 617, "Socks Length", 0, "socks", 0.0f, 1.0f, 0.35f),
        VisualParam(97, 619, "Pants Length", 0, "underpants", 0.0f, 1.0f, 0.3f),
        VisualParam(98, 624, "Pants Waist", 0, "underpants", 0.0f, 1.0f, 0.8f),
        VisualParam(99, 625, "Leg_Pantflair", 0, "pants", 0.0f, 1.5f, 0.0f),
        VisualParam(100, 629, "Forehead Angle", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(101, 637, "Body Fat", 0, "shape", 0.0f, 1.0f, 0.0f),
        VisualParam(102, 638, "Low_Crotch", 0, "pants", 0.0f, 1.3f, 0.0f),
        VisualParam(103, 646, "Egg_Head", 0, "shape", -1.3f, 1.0f, 0.0f),
        VisualParam(104, 647, "Squash_Stretch_Head", 0, "shape", -0.5f, 1.0f, 0.0f),
        VisualParam(105, 649, "Torso Muscles", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(106, 650, "Eyelid_Corner_Up", 0, "shape", -1.3f, 1.2f, 0.0f),
        VisualParam(107, 652, "Leg Muscles", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(108, 653, "Tall_Lips", 0, "shape", -1.0f, 2.0f, 0.0f),
        VisualParam(109, 654, "Shoe_Toe_Thick", 0, "shoes", 0.0f, 2.0f, 0.0f),
        VisualParam(110, 656, "Crooked_Nose", 0, "shape", -2.0f, 2.0f, 0.0f),
        VisualParam(111, 659, "Mouth Corner", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(112, 662, "Face Shear", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(113, 663, "Shift_Mouth", 0, "shape", -2.0f, 2.0f, 0.0f),
        VisualParam(114, 664, "Pop_Eye", 0, "shape", -1.3f, 1.3f, 0.0f),
        VisualParam(115, 665, "Jaw_Jut", 0, "shape", -2.0f, 2.0f, 0.0f),
        VisualParam(116, 674, "Hair_Shear_Back", 0, "hair", -1.0f, 2.0f, -0.3f),
        VisualParam(117, 675, "Hand Size", 0, "shape", -0.3f, 0.3f, 0.0f),
        VisualParam(118, 676, "Love_Handles", 0, "shape", -1.0f, 2.0f, 0.0f),
        VisualParam(119, 678, "Torso Muscles", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(120, 682, "Head Size", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(121, 683, "Neck Thickness", 0, "shape", -0.4f, 0.2f, -0.15f),
        VisualParam(122, 684, "Breast_Female_Cleavage", 0, "shape", -0.3f, 1.3f, 0.0f),
        VisualParam(123, 685, "Chest_Male_No_Pecs", 0, "shape", -0.5f, 1.1f, 0.0f),
        VisualParam(124, 690, "Eye Size", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(125, 692, "Leg Length", 0, "shape", -1.0f, 1.0f, 0.0f),
        VisualParam(126, 693, "Arm Length", 0, "shape", -1.0f, 1.0f, 0.6f),
        VisualParam(127, 700, "Lipstick Color", 0, "skin", 0.0f, 1.0f, 0.25f),
        VisualParam(128, 701, "Lipstick", 0, "skin", 0.0f, 0.9f, 0.0f),
        VisualParam(129, 702, "Lipgloss", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(130, 703, "Eyeliner", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(131, 704, "Blush", 0, "skin", 0.0f, 0.9f, 0.0f),
        VisualParam(132, 705, "Blush Color", 0, "skin", 0.0f, 1.0f, 0.5f),
        VisualParam(133, 706, "Out Shdw Opacity", 0, "skin", 0.2f, 1.0f, 0.6f),
        VisualParam(134, 707, "Outer Shadow", 0, "skin", 0.0f, 0.7f, 0.0f),
        VisualParam(135, 708, "Out Shdw Color", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(136, 709, "Inner Shadow", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(137, 710, "Nail Polish", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(138, 711, "Blush Opacity", 0, "skin", 0.0f, 1.0f, 0.5f),
        VisualParam(139, 712, "In Shdw Color", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(140, 713, "In Shdw Opacity", 0, "skin", 0.2f, 1.0f, 0.7f),
        VisualParam(141, 714, "Eyeliner Color", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(142, 715, "Nail Polish Color", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(143, 750, "Eyebrow Density", 0, "hair", 0.0f, 1.0f, 0.7f),
        VisualParam(144, 752, "Hair Thickness", 0, "hair", 0.0f, 1.0f, 0.5f),
        VisualParam(145, 753, "Saddlebags", 0, "shape", -0.5f, 3.0f, 0.0f),
        VisualParam(146, 754, "Hair_Taper_Back", 0, "hair", -1.0f, 2.0f, 0.0f),
        VisualParam(147, 755, "Hair_Taper_Front", 0, "hair", -1.5f, 1.5f, 0.05f),
        VisualParam(148, 756, "Neck Length", 0, "shape", -1.0f, 1.0f, 0.0f),
        VisualParam(149, 757, "Lower_Eyebrows", 0, "hair", -4.0f, 2.0f, -1.0f),
        VisualParam(150, 758, "Lower_Bridge_Nose", 0, "shape", -1.5f, 1.5f, 0.0f),
        VisualParam(151, 759, "Low_Septum_Nose", 0, "shape", -1.0f, 1.5f, 0.5f),
        VisualParam(152, 760, "Jaw_Angle", 0, "shape", -1.2f, 2.0f, 0.0f),
        VisualParam(153, 762, "Hair_Shear_Front", 0, "hair", 0.0f, 3.0f, 0.0f),
        VisualParam(154, 763, "Hair Volume", 0, "hair", 0.0f, 1.0f, 0.55f),
        VisualParam(155, 764, "Lip_Cleft_Deep", 0, "shape", -0.5f, 1.2f, 0.0f),
        VisualParam(156, 765, "Puffy_Lower_Lids", 0, "shape", -0.3f, 2.5f, 0.0f),
        VisualParam(157, 769, "Eye Depth", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(158, 773, "Head Length", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(159, 775, "Body Freckles", 0, "skin", 0.0f, 1.0f, 0.0f),
        VisualParam(160, 779, "Collar Back", 0, "undershirt", 0.0f, 1.0f, 0.84f),
        VisualParam(161, 780, "Collar Back", 0, "jacket", 0.0f, 1.0f, 0.8f),
        VisualParam(162, 781, "Collar Back", 0, "shirt", 0.0f, 1.0f, 0.78f),
        VisualParam(163, 785, "Pigtails", 0, "hair", 0.0f, 1.0f, 0.0f),
        VisualParam(164, 789, "Ponytail", 0, "hair", 0.0f, 1.0f, 0.0f),
        VisualParam(165, 795, "Butt Size", 0, "shape", 0.0f, 1.0f, 0.25f),
        VisualParam(166, 796, "Pointy_Ears", 0, "shape", -0.4f, 3.0f, 0.0f),
        VisualParam(167, 799, "Lip Ratio", 0, "shape", 0.0f, 1.0f, 0.5f),
        VisualParam(168, 800, "Sleeve Length", 0, "shirt", 0.0f, 1.0f, 0.89f),
        VisualParam(169, 801, "Shirt Bottom", 0, "shirt", 0.0f, 1.0f, 1.0f),
        VisualParam(170, 802, "Collar Front", 0, "shirt", 0.0f, 1.0f, 0.78f),
        VisualParam(171, 803, "shirt_red", 0, "shirt", 0.0f, 1.0f, 1.0f),
        VisualParam(172, 804, "shirt_green", 0, "shirt", 0.0f, 1.0f, 1.0f),
        VisualParam(173, 805, "shirt_blue", 0, "shirt", 0.0f, 1.0f, 1.0f),
        VisualParam(174, 806, "pants_red", 0, "pants", 0.0f, 1.0f, 1.0f),
        VisualParam(175, 807, "pants_green", 0, "pants", 0.0f, 1.0f, 1.0f),
        VisualParam(176, 808, "pants_blue", 0, "pants", 0.0f, 1.0f, 1.0f),
        VisualParam(177, 812, "shoes_red", 0, "shoes", 0.0f, 1.0f, 1.0f),
        VisualParam(178, 813, "shoes_green", 0, "shoes", 0.0f, 1.0f, 1.0f),
        VisualParam(179, 814, "Waist Height", 0, "pants", 0.0f, 1.0f, 1.0f),
        VisualParam(180, 815, "Pants Length", 0, "pants", 0.0f, 1.0f, 0.8f),
        VisualParam(181, 816, "Loose Lower Clothing", 0, "pants", 0.0f, 1.0f, 0.0f),
        VisualParam(182, 817, "shoes_blue", 0, "shoes", 0.0f, 1.0f, 1.0f),
        VisualParam(183, 818, "socks_red", 0, "socks", 0.0f, 1.0f, 1.0f),
        VisualParam(184, 819, "socks_green", 0, "socks", 0.0f, 1.0f, 1.0f),
        VisualParam(185, 820, "socks_blue", 0, "socks", 0.0f, 1.0f, 1.0f),
        VisualParam(186, 821, "undershirt_red", 0, "undershirt", 0.0f, 1.0f, 1.0f),
        VisualParam(187, 822, "undershirt_green", 0, "undershirt", 0.0f, 1.0f, 1.0f),
        VisualParam(188, 823, "undershirt_blue", 0, "undershirt", 0.0f, 1.0f, 1.0f),
        VisualParam(189, 824, "underpants_red", 0, "underpants", 0.0f, 1.0f, 1.0f),
        VisualParam(190, 825, "underpants_green", 0, "underpants", 0.0f, 1.0f, 1.0f),
        VisualParam(191, 826, "underpants_blue", 0, "underpants", 0.0f, 1.0f, 1.0f),
        VisualParam(192, 827, "gloves_red", 0, "gloves", 0.0f, 1.0f, 1.0f),
        VisualParam(193, 828, "Loose Upper Clothing", 0, "shirt", 0.0f, 1.0f, 0.0f),
        VisualParam(194, 829, "gloves_green", 0, "gloves", 0.0f, 1.0f, 1.0f),
        VisualParam(195, 830, "gloves_blue", 0, "gloves", 0.0f, 1.0f, 1.0f),
        VisualParam(196, 834, "jacket_red", 0, "jacket", 0.0f, 1.0f, 1.0f),
        VisualParam(197, 835, "jacket_green", 0, "jacket", 0.0f, 1.0f, 1.0f),
        VisualParam(198, 836, "jacket_blue", 0, "jacket", 0.0f, 1.0f, 1.0f),
        VisualParam(199, 840, "Shirtsleeve_flair", 0, "shirt", 0.0f, 1.5f, 0.0f),
        VisualParam(200, 841, "Bowed_Legs", 0, "shape", -1.0f, 1.0f, 0.0f),
        VisualParam(201, 842, "Hip Length", 0, "shape", -1.0f, 1.0f, 0.0f),
        VisualParam(202, 844, "Glove Fingers", 0, "gloves", 0.01f, 1.0f, 1.0f),
        VisualParam(203, 848, "skirt_bustle", 0, "skirt", 0.0f, 2.0f, 0.2f),
        VisualParam(204, 858, "Skirt Length", 0, "skirt", 0.01f, 1.0f, 0.4f),
        VisualParam(205, 859, "Slit Front", 0, "skirt", 0.0f, 1.0f, 1.0f),
        VisualParam(206, 860, "Slit Back", 0, "skirt", 0.0f, 1.0f, 1.0f),
        VisualParam(207, 861, "Slit Left", 0, "skirt", 0.0f, 1.0f, 1.0f),
        VisualParam(208, 862, "Slit Right", 0, "skirt", 0.0f, 1.0f, 1.0f),
        VisualParam(209, 863, "skirt_looseness", 0, "skirt", 0.0f, 1.0f, 0.333f),
        VisualParam(210, 868, "Shirt Wrinkles", 3, "shirt", 0.0f, 1.0f, 0.0f),
        VisualParam(211, 869, "Pants Wrinkles", 3, "pants", 0.0f, 1.0f, 0.0f),
        VisualParam(212, 877, "Jacket Wrinkles", 3, "jacket", 0.0f, 1.0f, 0.0f),
        VisualParam(213, 879, "Male_Package", 0, "shape", -0.5f, 2.0f, 0.0f),
        VisualParam(214, 880, "Eyelid_Inner_Corner_Up", 0, "shape", -1.3f, 1.2f, 0.0f),
        VisualParam(215, 921, "skirt_red", 0, "skirt", 0.0f, 1.0f, 1.0f),
        VisualParam(216, 922, "skirt_green", 0, "skirt", 0.0f, 1.0f, 1.0f),
        VisualParam(217, 923, "skirt_blue", 0, "skirt", 0.0f, 1.0f, 1.0f),
        VisualParam(218, 10000, "Breast_Physics_Mass", 0, "physics", 0.1f, 1.0f, 0.1f),
        VisualParam(219, 10001, "Breast_Physics_Gravity", 0, "physics", 0.0f, 30.0f, 0.0f),
        VisualParam(220, 10002, "Breast_Physics_Drag", 0, "physics", 0.0f, 10.0f, 1.0f),
        VisualParam(221, 10003, "Breast_Physics_UpDown_Max_Effect", 0, "physics", 0.0f, 3.0f, 0.0f),
        VisualParam(222, 10004, "Breast_Physics_UpDown_Spring", 0, "physics", 0.0f, 100.0f, 10.0f),
        VisualParam(223, 10005, "Breast_Physics_UpDown_Gain", 0, "physics", 1.0f, 100.0f, 10.0f),
        VisualParam(224, 10006, "Breast_Physics_UpDown_Damping", 0, "physics", 0.0f, 1.0f, 0.2f),
        VisualParam(225, 10007, "Breast_Physics_InOut_Max_Effect", 0, "physics", 0.0f, 3.0f, 0.0f),
        VisualParam(226, 10008, "Breast_Physics_InOut_Spring", 0, "physics", 0.0f, 100.0f, 10.0f),
        VisualParam(227, 10009, "Breast_Physics_InOut_Gain", 0, "physics", 1.0f, 100.0f, 10.0f),
        VisualParam(228, 10010, "Breast_Physics_InOut_Damping", 0, "physics", 0.0f, 1.0f, 0.2f),
        VisualParam(229, 10011, "Belly_Physics_Mass", 0, "physics", 0.1f, 1.0f, 0.1f),
        VisualParam(230, 10012, "Belly_Physics_Gravity", 0, "physics", 0.0f, 30.0f, 0.0f),
        VisualParam(231, 10013, "Belly_Physics_Drag", 0, "physics", 0.0f, 10.0f, 1.0f),
        VisualParam(232, 10014, "Belly_Physics_UpDown_Max_Effect", 0, "physics", 0.0f, 3.0f, 0.0f),
        VisualParam(233, 10015, "Belly_Physics_UpDown_Spring", 0, "physics", 0.0f, 100.0f, 10.0f),
        VisualParam(234, 10016, "Belly_Physics_UpDown_Gain", 0, "physics", 1.0f, 100.0f, 10.0f),
        VisualParam(235, 10017, "Belly_Physics_UpDown_Damping", 0, "physics", 0.0f, 1.0f, 0.2f),
        VisualParam(236, 10018, "Butt_Physics_Mass", 0, "physics", 0.1f, 1.0f, 0.1f),
        VisualParam(237, 10019, "Butt_Physics_Gravity", 0, "physics", 0.0f, 30.0f, 0.0f),
        VisualParam(238, 10020, "Butt_Physics_Drag", 0, "physics", 0.0f, 10.0f, 1.0f),
        VisualParam(239, 10021, "Butt_Physics_UpDown_Max_Effect", 0, "physics", 0.0f, 3.0f, 0.0f),
        VisualParam(240, 10022, "Butt_Physics_UpDown_Spring", 0, "physics", 0.0f, 100.0f, 10.0f),
        VisualParam(241, 10023, "Butt_Physics_UpDown_Gain", 0, "physics", 1.0f, 100.0f, 10.0f),
        VisualParam(242, 10024, "Butt_Physics_UpDown_Damping", 0, "physics", 0.0f, 1.0f, 0.2f),
        VisualParam(243, 10025, "Butt_Physics_LeftRight_Max_Effect", 0, "physics", 0.0f, 3.0f, 0.0f),
        VisualParam(244, 10026, "Butt_Physics_LeftRight_Spring", 0, "physics", 0.0f, 100.0f, 10.0f),
        VisualParam(245, 10027, "Butt_Physics_LeftRight_Gain", 0, "physics", 1.0f, 100.0f, 10.0f),
        VisualParam(246, 10028, "Butt_Physics_LeftRight_Damping", 0, "physics", 0.0f, 1.0f, 0.2f),
        VisualParam(247, 10029, "Breast_Physics_LeftRight_Max_Effect", 0, "physics", 0.0f, 3.0f, 0.0f),
        VisualParam(248, 10030, "Breast_Physics_LeftRight_Spring", 0, "physics", 0.0f, 100.0f, 10.0f),
        VisualParam(249, 10031, "Breast_Physics_LeftRight_Gain", 0, "physics", 1.0f, 100.0f, 10.0f),
        VisualParam(250, 10032, "Breast_Physics_LeftRight_Damping", 0, "physics", 0.0f, 1.0f, 0.2f),
        VisualParam(251, 11000, "AppearanceMessage_Version", 0, null, 0.0f, 255.0f, 0.0f),
        VisualParam(252, 11001, "Hover", 0, "shape", -2.0f, 2.0f, 0.0f),
    )

    private val byIdMap: Map<Int, VisualParam> = TRANSMITTED.associateBy { it.id }

    fun byId(id: Int): VisualParam? = byIdMap[id]
    fun byWireIndex(index: Int): VisualParam? = TRANSMITTED.getOrNull(index)

    /**
     * U8_to_F32 (llquantize.h): linear across [minWeight, maxWeight], with the viewer's
     * zero-snap — a decoded weight within one U8 step of 0 becomes exactly 0.0.
     */
    fun byteToWeight(param: VisualParam, byte: Int): Float {
        val range = param.maxWeight - param.minWeight
        val w = param.minWeight + (byte.coerceIn(0, 255) / 255f) * range
        return if (kotlin.math.abs(w) < range / 255f) 0f else w
    }

    /**
     * F32_to_U8 (llquantize.h): clamp, normalise, floor(v * 255) — truncating, not rounding.
     */
    fun weightToByte(param: VisualParam, weight: Float): Int {
        val range = param.maxWeight - param.minWeight
        if (range <= 0f) return 0
        val v = ((weight - param.minWeight) / range).coerceIn(0f, 1f)
        return kotlin.math.floor((v * 255f).toDouble()).toInt().coerceIn(0, 255)
    }

    /**
     * Decode an AvatarAppearance visual-param byte list into param id -> weight. Bytes beyond
     * the table are ignored, exactly as the viewer's parse loop does when its param iterator
     * runs out; a short list decodes what it has.
     */
    fun decodeWeights(bytes: List<Int>): Map<Int, Float> {
        val out = LinkedHashMap<Int, Float>(bytes.size)
        for ((index, b) in bytes.withIndex()) {
            val param = byWireIndex(index) ?: break
            out[param.id] = byteToWeight(param, b)
        }
        return out
    }

    /** Encode id -> weight back into wire bytes, in wire order; missing params send their default weight. */
    fun encodeWeights(weights: Map<Int, Float>): List<Int> =
        TRANSMITTED.map { p -> weightToByte(p, weights[p.id] ?: p.defaultWeight) }
}
