package com.radiopit.ui.theme

import androidx.compose.ui.graphics.Color

// Same palette as the web player's dark theme (--accent, --accent-2, --bg, --surface, ... in
// web/public/style.css): indigo primary, cyan secondary, near-black blue-tinted surfaces.
val Primary = Color(0xFF6366F1)
val PrimaryHover = Color(0xFF818CF8)
val Secondary = Color(0xFF22D3EE)
val Background = Color(0xFF0A0A0F)
val Surface = Color(0xFF14141C)
val SurfaceVariant = Color(0xFF1B1B26)
val Border = Color(0xFF252533)
val CardHoverBorder = Color(0xFF3A3A55)
val AccentContainer = Color(0xFF1D1D44)
val ChipBackground = Color(0xFF23233A)
val OnPrimary = Color(0xFFFFFFFF)
val OnBackground = Color(0xFFF4F4F5)
val OnSurface = Color(0xFFF4F4F5)
val OnSurfaceVariant = Color(0xFF8B8BA0)
val Error = Color(0xFFEF4444)

// The web player's floating player bar (--glass / --glass-border).
val Glass = Color(0xC71B1B26)
val GlassBorder = Color(0xFF33334A)

// Backdrop for the full-screen showcase surfaces — the Now Playing screen here, the Cast receiver's
// body in web/public/cast-receiver.html, and the web player's own Now Playing overlay (--np-bg in
// web/public/style.css), which must all stay the same colour: they are the same thing seen on a
// phone, on a TV and in a browser. It is also the colour of the tile baked into ic_radiopit_logo
// and into web/public/icons/icon.svg, so the logo drawn on this background shows only its white
// arcs and reads as a watermark rather than a pasted-on icon. Changing one means changing all.
val ShowcaseBackground = Color(0xFF1C2033)
