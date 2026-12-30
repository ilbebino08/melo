/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.components

import `in`.melo.ui.theme.MeloMotion
import `in`.melo.presentation.icons.meloPainter
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import coil.annotation.ExperimentalCoilApi
import coil.compose.SubcomposeAsyncImage
import coil.compose.SubcomposeAsyncImageContent
import coil.memory.MemoryCache
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Dimension
import coil.size.Size
import `in`.melo.R
import `in`.melo.utils.LocalArtworkUri

internal const val MaxSafeAlbumArtDimensionPx = 2048
private const val AlbumArtCrossfadeMillis = 350
internal val SafeOriginalAlbumArtSize = Size(MaxSafeAlbumArtDimensionPx, MaxSafeAlbumArtDimensionPx)

@OptIn(ExperimentalCoilApi::class, ExperimentalComposeUiApi::class)
@Composable
fun OptimizedAlbumArt(
    uri: Any?,
    title: String,
    modifier: Modifier = Modifier,
    targetSize: Size = SafeOriginalAlbumArtSize,
    placeholderModel: Any? = null,
    crossfadeMillis: Int = AlbumArtCrossfadeMillis,
) {
    val context = LocalContext.current
    val artDescription = androidx.compose.ui.res.stringResource(R.string.common_album_art_for_title, title)
    val requestTargetSize = remember(targetSize) {
        safeAlbumArtTargetSize(targetSize)
    }

    if (renderDirectAlbumArt(
            model = uri,
            title = title,
            modifier = modifier
        )
    ) {
        return
    }

    val requestModel = remember(context, uri, requestTargetSize, crossfadeMillis) {
        albumArtRequest(context, uri, requestTargetSize, crossfadeMillis)
    }
    var lastSuccessPainter by remember(requestModel.data) { mutableStateOf<Painter?>(null) }

    // Use SubcomposeAsyncImage with Coil's native crossfade instead of Crossfade wrapper
    // This avoids recompositions on painter.state changes during scroll.
    SubcomposeAsyncImage(
        model = requestModel,
        contentDescription = artDescription,
        modifier = modifier,
        contentScale = ContentScale.Crop,
        onSuccess = { state ->
            lastSuccessPainter = state.painter
        },
        loading = { state ->
            val cachedPainter = state.painter ?: lastSuccessPainter
            if (cachedPainter != null) {
                SubcomposeAsyncImageContent(painter = cachedPainter)
            } else if (placeholderModel != null) {
                 SubcomposeAsyncImage(
                    model = placeholderModel,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    loading = { PlaceholderContent(title = title) },
                    error = { PlaceholderContent(title = title) }
                )
            } else {
                PlaceholderContent(title = title)
            }
        },
        error = {
            val cachedPainter = lastSuccessPainter
            if (cachedPainter != null) {
                SubcomposeAsyncImageContent(painter = cachedPainter)
            } else {
                PlaceholderContent(title = title)
            }
        },
        success = {
            SubcomposeAsyncImageContent()
        }
    )
}

@Composable
private fun PlaceholderContent(title: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = meloPainter(R.drawable.ic_music_placeholder),
            contentDescription = "$title placeholder",
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(96.dp),
            colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(
                MaterialTheme.colorScheme.onSurfaceVariant
            ),
        )
    }
}

@Composable
private fun renderDirectAlbumArt(
    model: Any?,
    title: String,
    modifier: Modifier
): Boolean {
    val artDescription = androidx.compose.ui.res.stringResource(R.string.common_album_art_for_title, title)
    return when (model) {
        is ImageRequest -> renderDirectAlbumArt(model.data, title, modifier)
        is ImageVector -> {
            Image(
                imageVector = model,
                contentDescription = artDescription,
                contentScale = ContentScale.Crop,
                modifier = modifier.fillMaxSize()
            )
            true
        }
        is Painter -> {
            Image(
                painter = model,
                contentDescription = artDescription,
                contentScale = ContentScale.Crop,
                modifier = modifier.fillMaxSize()
            )
            true
        }
        is ImageBitmap -> {
            Image(
                bitmap = model,
                contentDescription = artDescription,
                contentScale = ContentScale.Crop,
                modifier = modifier.fillMaxSize()
            )
            true
        }
        is Bitmap -> {
            Image(
                bitmap = model.asImageBitmap(),
                contentDescription = artDescription,
                contentScale = ContentScale.Crop,
                modifier = modifier.fillMaxSize()
            )
            true
        }
        else -> false
    }
}

/** What [OptimizedAlbumArt] asks for, so a cover loaded ahead with it is found in memory. */
internal fun albumArtRequest(
    context: Context,
    uri: Any?,
    targetSize: Size,
    crossfadeMillis: Int = AlbumArtCrossfadeMillis,
): ImageRequest {
    val size = safeAlbumArtTargetSize(targetSize)
    val memoryCacheKey = albumArtMemoryCacheKey(uri, size)?.let { MemoryCache.Key(it) }
    if (uri is ImageRequest) {
        return uri.newBuilder(context).apply {
            size(size)
            if (uri.memoryCacheKey == null) memoryCacheKey(memoryCacheKey)
            placeholderMemoryCacheKey(uri.placeholderMemoryCacheKey ?: uri.memoryCacheKey ?: memoryCacheKey)
        }.build()
    }
    val isStableLocalArtwork = when (uri) {
        is String -> LocalArtworkUri.isLocalArtworkUri(uri)
        is Uri -> LocalArtworkUri.isLocalArtworkUri(uri)
        else -> false
    }
    return ImageRequest.Builder(context)
        .data(uri)
        .crossfade(crossfadeMillis) // Use Coil's native crossfade
        .error(R.drawable.ic_music_placeholder)
        .size(size)
        .memoryCachePolicy(CachePolicy.ENABLED)
        .diskCachePolicy(if (isStableLocalArtwork) CachePolicy.DISABLED else CachePolicy.ENABLED)
        .memoryCacheKey(memoryCacheKey)
        .placeholderMemoryCacheKey(memoryCacheKey)
        .build()
}

internal fun safeAlbumArtTargetSize(targetSize: Size): Size {
    return if (targetSize == Size.ORIGINAL) {
        SafeOriginalAlbumArtSize
    } else {
        targetSize
    }
}

internal fun albumArtMemoryCacheKey(model: Any?, targetSize: Size): String? {
    val data = when (model) {
        is ImageRequest -> model.data
        else -> model
    } ?: return null

    val baseKey = when (data) {
        is String -> data.takeIf { it.isNotBlank() }
        is Uri -> data.toString().takeIf { it.isNotBlank() }
        else -> null
    } ?: return null

    if (targetSize == Size.ORIGINAL) return baseKey

    val width = (targetSize.width as? Dimension.Pixels)?.px
    val height = (targetSize.height as? Dimension.Pixels)?.px
    return if (width != null && height != null) {
        "${baseKey}_${width}x${height}"
    } else {
        "${baseKey}_${targetSize.width}x${targetSize.height}"
    }
}



//@Composable
//fun OptimizedAlbumArt(
//    uri: String?,
//    title: String,
//    expansionFraction: Float,
//    modifier: Modifier = Modifier,
//    targetSize: Size = Size.ORIGINAL
//) {
//    val context = LocalContext.current
//
//    val painter = rememberAsyncImagePainter(
//        model = ImageRequest.Builder(context)
//            .data(uri)
//            .crossfade(false)
//            .placeholder(R.drawable.ic_music_placeholder)
//            .error(R.drawable.rounded_broken_image_24)
//            .size(targetSize) // Usar el parámetro targetSize
//            .memoryCachePolicy(CachePolicy.ENABLED)
//            .diskCachePolicy(CachePolicy.ENABLED)
//            .build(),
//        onState = { state ->
//            Timber.tag("OptimizedAlbumArt")
//                .d("Painter State (Size: $targetSize): $state for URI: $uri")
//            if (state is AsyncImagePainter.State.Error) {
//                Timber.tag("OptimizedAlbumArt")
//                    .e(state.result.throwable, "Coil Error State for URI: $uri")
//            }
//        }
//    )
//
//    val imageContainerModifier = modifier
//        .padding(vertical = lerp(4.dp, 16.dp, expansionFraction))
//        .fillMaxWidth(lerp(0.5f, 0.8f, expansionFraction))
//        .aspectRatio(1f)
//        //.clip(RoundedCornerShape(lerp(16.dp, 24.dp, expansionFraction)))
//        .graphicsLayer {
//            clip = true
//            alpha = expansionFraction
//        }
//
//    Crossfade(
//        targetState = painter.state,
//        modifier = imageContainerModifier,
//        animationSpec = tween(durationMillis = MeloMotion.Emphasised),
//        label = "AlbumArtCrossfade"
//    ) { currentState ->
//        when (currentState) {
//            is AsyncImagePainter.State.Loading,
//            is AsyncImagePainter.State.Empty -> { // Show static placeholder for Loading and Empty states
//                Image(
//                    painter = meloPainter(id = R.drawable.ic_music_placeholder),
//                    contentDescription = "$title placeholder", // Adjusted content description
//                    contentScale = ContentScale.Crop,
//                    modifier = Modifier.fillMaxSize(),
//                    colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onSurfaceVariant)
//                )
//            }
//            is AsyncImagePainter.State.Error -> {
//                Timber.tag("OptimizedAlbumArt")
//                    .e(currentState.result.throwable, "Displaying error placeholder for URI: $uri")
//                Image(
//                    painter = meloPainter(id = R.drawable.rounded_broken_image_24),
//                    contentDescription = "Error loading album art for $title",
//                    contentScale = ContentScale.Crop,
//                    modifier = Modifier.fillMaxSize()
//                )
//            }
//            is AsyncImagePainter.State.Success -> {
//                Image(
//                    painter = currentState.painter,
//                    contentDescription = "Album art of $title",
//                    contentScale = ContentScale.Crop,
//                    modifier = Modifier.fillMaxSize()
//                )
//            }
//            // Note: AsyncImagePainter.State.Empty is now handled with Loading.
//            // If a distinct visual for Empty is needed and it's different from Loading,
//            // it would need its own branch. For now, grouped with Loading to show the static placeholder.
//        }
//    }
//}
