/*
 * ************************************************************************
 *  SubtitlesSurfaceView.kt
 * *************************************************************************
 * Copyright © 2026 VLC authors and VideoLAN
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 * **************************************************************************
 *
 *
 */

package org.videolan.vlc.gui.view

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import android.view.View
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The surface libVLC draws subtitles on.
 *
 * libVLC's VideoHelper gives this surface the very same LayoutParams as the video surface.
 * In the scale modes that crop the picture (fit screen, 100 % on a large video, ...) the video
 * surface is larger than the screen, and the subtitles, which are drawn at the bottom of that
 * surface, end up off screen.
 *
 * This view keeps the size libVLC asks for as long as it fits in its parent (the surface frame,
 * which covers the visible video area). When it does not, it shrinks itself uniformly so that it
 * fits, keeping its aspect ratio so the subtitles are not distorted. The parent centres it, as it
 * centres the video surface, so the subtitles end up where they would be in "best fit" mode.
 * The LayoutParams are never modified, because they are shared with the video surface.
 */
class SubtitlesSurfaceView @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr) {

    private var measuredParentWidth = 0
    private var measuredParentHeight = 0

    private val parentLayoutListener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
        // The parent is measured after its children, so a change of the visible area
        // (rotation, fold, window resize) is only known once the parent has been laid out.
        if (v.width != measuredParentWidth || v.height != measuredParentHeight) post { requestLayout() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        (parent as? View)?.addOnLayoutChangeListener(parentLayoutListener)
    }

    override fun onDetachedFromWindow() {
        (parent as? View)?.removeOnLayoutChangeListener(parentLayoutListener)
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val parentView = parent as? View ?: return
        measuredParentWidth = parentView.width
        measuredParentHeight = parentView.height
        val width = measuredWidth
        val height = measuredHeight
        if (width <= 0 || height <= 0 || measuredParentWidth <= 0 || measuredParentHeight <= 0) return
        val scale = min(measuredParentWidth.toFloat() / width, measuredParentHeight.toFloat() / height)
        if (scale >= 1f) return
        setMeasuredDimension((width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
    }
}
