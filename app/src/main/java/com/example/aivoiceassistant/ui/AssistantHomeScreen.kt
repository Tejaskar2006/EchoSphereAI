package com.example.aivoiceassistant.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.example.aivoiceassistant.Message
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.runtime.Composable

import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.Box

import androidx.compose.material3.Text
import kotlin.math.min
/**
 * AssistantHomeScreen updated with chat preview area showing recent messages.
 *
 * Usage:
 * - Pass messages = viewModel.messages.collectAsState().value
 * - onSendMessage will be called when user sends text from the input field
 */

@Composable
fun AssistantHomeScreen(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    messages: List<Message> = emptyList(),
    maxPreviewMessages: Int = 5,
    onMicClick: () -> Unit = {},
    onCameraClick: () -> Unit = {},
    onAlarmClick: () -> Unit = {},
    onCallClick: () -> Unit = {},
    onWakeClick: () -> Unit = {},
    onSendMessage: (String) -> Unit = {}
) {
    val horizontalPadding = if (compact) 12.dp else 20.dp
    val verticalPadding = if (compact) 12.dp else 24.dp
    val spacerLarge = if (compact) 12.dp else 36.dp
    val bigGSize = if (compact) 96.dp else 150.dp

    Surface(
        modifier = modifier.fillMaxSize(),
        color = Color(0xFF070707)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = horizontalPadding, vertical = verticalPadding),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            TopHeader(compact = compact)
            Spacer(modifier = Modifier.height(spacerLarge))
            BigG(size = bigGSize, compact = compact)
            Spacer(modifier = Modifier.height(if (compact) 12.dp else 24.dp))
            SearchBubble(text = "How can I assist you today?", compact = compact)
            Spacer(modifier = Modifier.height(if (compact) 10.dp else 22.dp))

            // Chat preview area: shows last N messages
            ChatPreview(
                messages = messages,
                compact = compact,
                maxPreview = maxPreviewMessages
            )

            Spacer(modifier = Modifier.height(if (compact) 10.dp else 18.dp))

            ActionRow(
                compact = compact,
                onMicClick = onMicClick,
                onCameraClick = onCameraClick,
                onAlarmClick = onAlarmClick,
                onCallClick = onCallClick
            )

            Spacer(modifier = Modifier.height(if (compact) 12.dp else 20.dp))

            MessageInput(onSendMessage = onSendMessage, compact = compact)

            Spacer(modifier = Modifier.weight(1f))

//            WakeButton(onWakeClick = onWakeClick, compact = compact)
            Spacer(modifier = Modifier.height(if (compact) 8.dp else 16.dp))
        }
    }
}

@Composable
private fun BigG(size: Dp = 150.dp, compact: Boolean = false) {
    val density = LocalDensity.current // 1. Get the current density

    Box(
        modifier = Modifier
            .size(size),
        contentAlignment = Alignment.Center
    ) {
        // drawBehind to render a radial gradient circle matching the composable size
        Box(
            modifier = Modifier
                .matchParentSize()
                .drawBehind {
                    // 2. Convert Dp to pixels for drawing operations
                    val sizeInPx = with(density) { size.toPx() }
                    val radius = min(sizeInPx, sizeInPx) / 2f
                    val center = Offset(sizeInPx / 2f, sizeInPx / 2f)

                    val radial = Brush.radialGradient(
                        colors = listOf(Color(0xFF5EEAD4), Color(0xFF60A5FA), Color(0xFFA78BFA)),
                        center = center,
                        radius = radius
                    )

                    drawCircle(
                        brush = radial,
                        radius = radius,
                        center = center
                    )
                }

        )

        Text(
            text = "E",
            fontSize = if (compact) 72.sp else 120.sp,
            fontWeight = FontWeight.ExtraBold,
            color = Color.White,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun TopHeader(compact: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (compact) 2.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(if (compact) 28.dp else 36.dp)
                .background(
                    brush = Brush.linearGradient(
                        listOf(Color(0xFF2DD4BF), Color(0xFF6366F1), Color(0xFFF97316))
                    ),
                    shape = CircleShape
                )
        )
        Spacer(modifier = Modifier.width(if (compact) 8.dp else 12.dp))
        Text(
            text = "echosphere AI",
            color = Color.White,
            fontSize = if (compact) 16.sp else 20.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun SearchBubble(text: String, compact: Boolean = false) {
    Card(
        shape = RoundedCornerShape(28.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(if (compact) 44.dp else 56.dp)
            .shadow(2.dp, RoundedCornerShape(28.dp)),
    ) {
        Box(
            modifier = Modifier
                .background(Color(0xFF111111))
                .fillMaxSize(),
            contentAlignment = Alignment.CenterStart
        ) {
            Text(
                text = text,
                modifier = Modifier.padding(start = if (compact) 12.dp else 20.dp),
                color = Color(0xFFB3B3B3),
                fontSize = if (compact) 14.sp else 16.sp
            )
        }
    }
}

/**
 * ChatPreview - shows a small scrollable preview of recent messages.
 */
@Composable
private fun ChatPreview(messages: List<Message>, compact: Boolean = false, maxPreview: Int = 5) {
    val previewList = if (messages.size <= maxPreview) messages else messages.takeLast(maxPreview)
    val listState = rememberLazyListState()

    // Height of preview area
    val previewHeight = if (compact) 120.dp else 160.dp

    Card(
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(previewHeight)
            .shadow(2.dp, RoundedCornerShape(16.dp)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0D0D0D))
    ) {
        if (previewList.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No recent messages", color = Color(0xFF8A8A8A))
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                itemsIndexed(previewList) { _, message ->
                    ChatPreviewBubble(message = message, compact = compact)
                }
            }
            LaunchedEffect(previewList.size) {
                // scroll to bottom when messages change
                if (previewList.isNotEmpty()) {
                    listState.animateScrollToItem(previewList.lastIndex)
                }
            }
        }
    }
}

@Composable
private fun ChatPreviewBubble(message: Message, compact: Boolean = false) {
    val bubbleMaxWidth = if (compact) 220.dp else 260.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp),
        horizontalArrangement = if (message.isUser) Arrangement.End else Arrangement.Start
    ) {
        Card(
            modifier = Modifier
                .widthIn(max = bubbleMaxWidth),
            colors = CardDefaults.cardColors(
                containerColor = if (message.isUser) Color(0xFF0B84FF).copy(alpha = 0.95f) else Color(0xFF1F1F1F)
            ),
            shape = RoundedCornerShape(12.dp)
        ) {
            Column(modifier = Modifier.padding(10.dp)) {
                // If the message has an image, display it above text (small thumbnail)
                message.image?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "message image",
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(if (compact) 72.dp else 92.dp)
                            .padding(bottom = 6.dp),
                        contentScale = ContentScale.Crop
                    )
                }
                Text(
                    text = message.text,
                    color = if (message.isUser) Color.White else Color(0xFFDDDDDD),
                    fontSize = if (compact) 12.sp else 14.sp
                )
            }
        }
    }
}

/**
 * ActionRow and Ripple IconButton (same ripple implementation from earlier)
 */
@Composable
private fun ActionRow(
    compact: Boolean = false,
    onMicClick: () -> Unit,
    onCameraClick: () -> Unit,
    onAlarmClick: () -> Unit,
    onCallClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        RippleIconButton(icon = Icons.Default.Mic, contentDesc = "Mic", onClick = onMicClick, compact = compact)
        RippleIconButton(icon = Icons.Default.CameraAlt, contentDesc = "Camera", onClick = onCameraClick, compact = compact)
        RippleIconButton(icon = Icons.Default.Alarm, contentDesc = "Alarm", onClick = onAlarmClick, compact = compact)
        RippleIconButton(icon = Icons.Default.Call, contentDesc = "Call", onClick = onCallClick, compact = compact)
    }
}

@Composable
private fun RippleIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDesc: String,
    onClick: () -> Unit,
    compact: Boolean = false
) {
    val size = if (compact) 52.dp else 64.dp
    val iconSize = if (compact) 22.dp else 28.dp
    val rippleColor = Color(0xFF98A8FF).copy(alpha = 0.26f)

    val ripple = remember { Animatable(0f) }
    val alphaAnim = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()

    Box(
        modifier = Modifier
            .size(size)
            .background(Color(0xFF111111), shape = CircleShape)
            .shadow(4.dp, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val maxRadius = size.toPx() / 2f
            val r = ripple.value * maxRadius
            val a = alphaAnim.value
            if (r > 0f && a > 0f) {
                drawCircle(color = rippleColor.copy(alpha = a), radius = r, center = this.center)
            }
        }

        Box(
            modifier = Modifier
                .size(size)
                .clickable {
                    scope.launch {
                        ripple.snapTo(0f)
                        alphaAnim.snapTo(0.6f)
                        ripple.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(durationMillis = 360, easing = FastOutSlowInEasing)
                        )
                        alphaAnim.animateTo(
                            targetValue = 0f,
                            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing)
                        )
                    }
                    scope.launch {
                        // small delay for ripple feel
                        delay(40)
                        onClick()
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = contentDesc, tint = Color.White, modifier = Modifier.size(iconSize))
        }
    }
}

/**
 * MessageInput — full Material3 TextField with IME support.
 */
@Composable
private fun MessageInput(onSendMessage: (String) -> Unit, compact: Boolean = false) {
    var message by remember { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current
    val height = if (compact) 44.dp else 56.dp
    val cornerRadius = 24.dp

    val containerColor = Color(0xFF0F0F0F)
    val placeholderColor = Color(0xFF666666)
    val textColor = Color.White
    val sendButtonColor = Color(0xFF0B84FF)

    Surface(
        shape = RoundedCornerShape(cornerRadius),
        color = containerColor,
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .padding(horizontal = 12.dp)
                .fillMaxSize()
        ) {
            TextField(
                value = message,
                onValueChange = { message = it },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                textStyle = TextStyle(color = textColor, fontSize = if (compact) 14.sp else 16.sp),
                placeholder = {
                    Text(
                        text = "Message...",
                        color = placeholderColor,
                        fontSize = if (compact) 14.sp else 16.sp
                    )
                },
                colors = TextFieldDefaults.colors(
                    focusedTextColor = textColor,
                    unfocusedTextColor = textColor,
                    disabledTextColor = textColor,
                    cursorColor = sendButtonColor,
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                    focusedPlaceholderColor = placeholderColor,
                    unfocusedPlaceholderColor = placeholderColor
                ),
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    imeAction = ImeAction.Send,
                    capitalization = KeyboardCapitalization.Sentences
                ),
                keyboardActions = KeyboardActions(
                    onSend = {
                        val trimmed = message.trim()
                        if (trimmed.isNotEmpty()) {
                            onSendMessage(trimmed)
                            message = ""
                        }
                        keyboard?.hide()
                    }
                )
            )

            Spacer(modifier = Modifier.width(8.dp))

            IconButton(
                onClick = {
                    val trimmed = message.trim()
                    if (trimmed.isNotEmpty()) {
                        onSendMessage(trimmed)
                        message = ""
                        keyboard?.hide()
                    }
                },
                enabled = message.isNotBlank()
            ) {
                Box(
                    modifier = Modifier
                        .size(if (compact) 34.dp else 36.dp)
                        .background(sendButtonColor, shape = CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Send, contentDescription = "Send", tint = Color.White, modifier = Modifier.size(if (compact) 16.dp else 18.dp))
                }
            }
        }
    }
}

//@Composable
//private fun WakeButton(onWakeClick: () -> Unit, compact: Boolean = false) {
//    val outerSize = if (compact) 88.dp else 112.dp
//    val innerBoxSize = if (compact) 72.dp else 88.dp
//    val strokePx = with(LocalDensity.current) { 4.dp.toPx() }
//
//    val pulseTransition = rememberInfiniteTransition()
//    val animated = pulseTransition.animateFloat(
//        initialValue = 0.9f,
//        targetValue = 1.08f,
//        animationSpec = infiniteRepeatable(
//            animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
//            repeatMode = RepeatMode.Reverse
//        )
//    )
//
//    Box(
//        modifier = Modifier
//            .fillMaxWidth(),
//        contentAlignment = Alignment.Center
//    ) {
//        Box(
//            modifier = Modifier
//                .size(outerSize)
//                .drawBehind {
//                    val center = Offset(size.width / 2f, size.height / 2f)
//                    val radius = size.minDimension / 2f
//                    drawCircle(
//                        brush = Brush.radialGradient(listOf(Color(0xFF98A8FF).copy(alpha = 0.20f), Color.Transparent)),
//                        radius = radius * animated.value,
//                        center = center
//                    )
//                    drawCircle(
//                        color = Color(0xFFBBBBFF),
//                        radius = radius * 0.44f,
//                        style = Stroke(width = strokePx)
//                    )
//                }
//                .clickable { onWakeClick() },
//            contentAlignment = Alignment.Center
//        ) {
//            Box(modifier = Modifier.size(innerBoxSize))
//        }
//
//        Column(horizontalAlignment = Alignment.CenterHorizontally) {
//            Spacer(modifier = Modifier.height(if (compact) 4.dp else 6.dp))
//            Text(text = "Wake", color = Color.White.copy(alpha = 0.95f), fontSize = if (compact) 12.sp else 14.sp)
//        }
//    }
//}

@Composable
@Preview(backgroundColor = 0xFF070707, showBackground = true)
fun PreviewAssistantHome() {
    val sample = listOf(
        Message("Hi, how can I help you?", isUser = false),
        Message("Set an alarm for 7 AM", isUser = true),
        Message("Done — alarm set for 7:00 AM", isUser = false)
    )
    AssistantHomeScreen(messages = sample)
}

@Composable
@Preview(backgroundColor = 0xFF070707, showBackground = true)
fun PreviewAssistantHomeCompact() {
    val sample = listOf(
        Message("Hi, how can I help you?", isUser = false),
        Message("Show me the weather", isUser = true),
        Message("It's sunny and 26°C", isUser = false)
    )
    AssistantHomeScreen(compact = true, messages = sample)
}
