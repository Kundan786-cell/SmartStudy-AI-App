package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.ai.GeminiClient
import com.example.data.model.ChatMessageEntity
import com.example.ui.theme.CyanSecondary
import com.example.ui.theme.IndigoPrimary
import com.example.ui.theme.StatusCritical
import com.example.ui.theme.StatusWarning
import kotlinx.coroutines.launch

@Composable
fun AiMentorScreen(
    messages: List<ChatMessageEntity>,
    isAiLoading: Boolean,
    onSendMessage: (String) -> Unit,
    onClearChat: () -> Unit,
    aiMentorError: String? = null,
    pendingChatPrompt: String? = null,
    failedChatPrompt: String? = null,
    onRetryFailedMessage: () -> Unit = {},
    onDismissError: () -> Unit = {},
    onDismissFailedPrompt: () -> Unit = {},
    isAiAvailable: Boolean = GeminiClient.isAvailable(),
    unavailableMessage: String = stringResource(R.string.ai_mentor_unavailable_notice),
    isImportInProgress: Boolean = false
) {
    var inputText by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    val hasPendingPrompt = pendingChatPrompt != null
    val hasFailedPrompt = failedChatPrompt != null
    val canSubmitNewPrompt =
        isAiAvailable && !isAiLoading && !hasPendingPrompt && !hasFailedPrompt && !isImportInProgress

    val promptSuggestions = listOf(
        "Lenz's Law & Faraday JEE problems",
        "Aldol vs Cannizzaro comparison",
        "Definite Integrals King's property",
        "Carnot Engine thermodynamic formulas",
        "Human physiology high yield NEET tips"
    )

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .testTag("ai_mentor_screen"),
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(IndigoPrimary.copy(alpha = 0.2f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = IndigoPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "SmartStudy AI Mentor",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(if (isAiAvailable) CyanSecondary else StatusWarning)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(
                                    if (isAiAvailable) R.string.ai_mentor_status_connected
                                    else R.string.ai_mentor_status_unavailable
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isAiAvailable) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    StatusWarning
                                },
                                modifier = Modifier.testTag("ai_mentor_status_text")
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onClearChat,
                    modifier = Modifier.testTag("clear_chat_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.DeleteSweep,
                        contentDescription = "Clear Chat",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val isCompactHeight = maxHeight < 360.dp

            var hasHandledInitialScroll by remember { mutableStateOf(false) }
            var prevMessagesSize by remember { mutableIntStateOf(messages.size) }
            var prevPendingPrompt by remember { mutableStateOf(pendingChatPrompt) }
            var prevIsAiLoading by remember { mutableStateOf(isAiLoading) }
            var prevCompactError by remember { mutableStateOf(if (isCompactHeight) aiMentorError else null) }
            var prevCompactFailed by remember { mutableStateOf(if (isCompactHeight) failedChatPrompt else null) }

            LaunchedEffect(
                isCompactHeight,
                messages.size,
                pendingChatPrompt,
                isAiLoading,
                failedChatPrompt,
                aiMentorError,
                isAiAvailable
            ) {
                val compactUnavailableCount = if (isCompactHeight && !isAiAvailable) 1 else 0
                val pendingCount = if (hasPendingPrompt) 1 else 0
                val loadingCount = if (isAiLoading) 1 else 0
                val compactErrorCount = if (isCompactHeight && aiMentorError != null) 1 else 0
                val compactFailedCount = if (isCompactHeight && hasFailedPrompt) 1 else 0
                val errorBannerIndex =
                    compactUnavailableCount + messages.size + pendingCount + loadingCount
                val totalListItems = errorBannerIndex + compactErrorCount + compactFailedCount

                val currentCompactError = if (isCompactHeight) aiMentorError else null
                val currentCompactFailed = if (isCompactHeight) failedChatPrompt else null

                if (!hasHandledInitialScroll) {
                    hasHandledInitialScroll = true
                    prevMessagesSize = messages.size
                    prevPendingPrompt = pendingChatPrompt
                    prevIsAiLoading = isAiLoading
                    prevCompactError = currentCompactError
                    prevCompactFailed = currentCompactFailed

                    if (isCompactHeight && aiMentorError != null) {
                        listState.animateScrollToItem(errorBannerIndex)
                    } else if (
                        totalListItems > 0 &&
                        (hasPendingPrompt || isAiLoading || (isCompactHeight && hasFailedPrompt) || messages.isNotEmpty())
                    ) {
                        listState.animateScrollToItem(totalListItems - 1)
                    }
                } else {
                    val compactErrorAppeared =
                        isCompactHeight && currentCompactError != null && currentCompactError != prevCompactError
                    val compactFailedAppeared =
                        isCompactHeight && currentCompactFailed != null && currentCompactFailed != prevCompactFailed
                    val pendingStarted =
                        pendingChatPrompt != null && pendingChatPrompt != prevPendingPrompt
                    val loadingStarted = isAiLoading && !prevIsAiLoading
                    val messagesGrew = messages.size > prevMessagesSize && messages.isNotEmpty()

                    prevMessagesSize = messages.size
                    prevPendingPrompt = pendingChatPrompt
                    prevIsAiLoading = isAiLoading
                    prevCompactError = currentCompactError
                    prevCompactFailed = currentCompactFailed

                    if (compactErrorAppeared) {
                        listState.animateScrollToItem(errorBannerIndex)
                    } else if (
                        totalListItems > 0 &&
                        (compactFailedAppeared || pendingStarted || loadingStarted || messagesGrew)
                    ) {
                        listState.animateScrollToItem(totalListItems - 1)
                    }
                }
            }

            Column(modifier = Modifier.fillMaxSize()) {
                if (!isCompactHeight) {
                    if (!isAiAvailable) {
                        AiMentorUnavailableBanner(unavailableMessage = unavailableMessage)
                    }

                    if (aiMentorError != null) {
                        AiMentorErrorBanner(
                            errorMessage = aiMentorError,
                            onDismissError = onDismissError
                        )
                    }
                }

                if (isAiAvailable) {
                    // Prompt Suggestions Strip
                    LazyRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(promptSuggestions) { prompt ->
                            ActionChip(
                                onClick = {
                                    if (canSubmitNewPrompt) {
                                        onSendMessage(prompt)
                                    }
                                },
                                enabled = canSubmitNewPrompt,
                                label = { Text(prompt, fontSize = 11.sp) }
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                // Chat Messages List
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .testTag("ai_mentor_chat_list"),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(vertical = 12.dp)
                ) {
                    if (isCompactHeight && !isAiAvailable) {
                        item(key = "unavailable_banner") {
                            AiMentorUnavailableBanner(
                                unavailableMessage = unavailableMessage,
                                horizontalPadding = 0.dp
                            )
                        }
                    }

                    items(messages, key = { it.id }) { msg ->
                        val isUser = msg.role == "user"
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
                        ) {
                            Card(
                                modifier = Modifier
                                    .widthIn(max = 320.dp)
                                    .testTag("chat_bubble_${msg.id}"),
                                shape = RoundedCornerShape(
                                    topStart = 16.dp,
                                    topEnd = 16.dp,
                                    bottomStart = if (isUser) 16.dp else 4.dp,
                                    bottomEnd = if (isUser) 4.dp else 16.dp
                                ),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isUser) IndigoPrimary
                                    else MaterialTheme.colorScheme.surfaceVariant
                                )
                            ) {
                                Column(modifier = Modifier.padding(14.dp)) {
                                    if (!isUser) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(bottom = 6.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.Psychology,
                                                contentDescription = null,
                                                tint = CyanSecondary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text(
                                                text = "SmartStudy Tutor",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = CyanSecondary
                                            )
                                        }
                                    }
                                    Text(
                                        text = msg.content,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (isUser) Color.White else MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }

                    if (pendingChatPrompt != null) {
                        item(key = "pending_prompt") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                Card(
                                    modifier = Modifier
                                        .widthIn(max = 320.dp)
                                        .testTag("ai_mentor_pending_prompt_card"),
                                    shape = RoundedCornerShape(
                                        topStart = 16.dp,
                                        topEnd = 16.dp,
                                        bottomStart = 16.dp,
                                        bottomEnd = 4.dp
                                    ),
                                    colors = CardDefaults.cardColors(
                                        containerColor = IndigoPrimary.copy(alpha = 0.72f)
                                    )
                                ) {
                                    Column(
                                        modifier = Modifier.padding(14.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = pendingChatPrompt,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = Color.White
                                        )
                                        val pendingCd = stringResource(R.string.ai_mentor_pending_cd)
                                        Row(
                                            modifier = Modifier.semantics {
                                                contentDescription = pendingCd
                                            },
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(12.dp),
                                                strokeWidth = 1.8.dp,
                                                color = Color.White
                                            )
                                            Text(
                                                text = stringResource(R.string.ai_mentor_pending_status),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color.White.copy(alpha = 0.9f)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (isAiLoading) {
                        item(key = "ai_loading_indicator") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Start
                            ) {
                                Card(
                                    modifier = Modifier.testTag("ai_mentor_loading_indicator"),
                                    shape = RoundedCornerShape(14.dp),
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = IndigoPrimary
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = "Synthesizing answer & exam tips...",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (isCompactHeight && aiMentorError != null) {
                        item(key = "error_banner") {
                            AiMentorErrorBanner(
                                errorMessage = aiMentorError,
                                onDismissError = onDismissError,
                                horizontalPadding = 0.dp
                            )
                        }
                    }

                    if (isCompactHeight && failedChatPrompt != null) {
                        item(key = "failed_prompt_card") {
                            AiMentorFailedPromptCard(
                                failedChatPrompt = failedChatPrompt,
                                isActionEnabled = !isAiLoading && !hasPendingPrompt,
                                onRetryFailedMessage = onRetryFailedMessage,
                                onDismissFailedPrompt = onDismissFailedPrompt,
                                horizontalPadding = 0.dp
                            )
                        }
                    }
                }

                if (!isCompactHeight && failedChatPrompt != null) {
                    AiMentorFailedPromptCard(
                        failedChatPrompt = failedChatPrompt,
                        isActionEnabled = !isAiLoading && !hasPendingPrompt,
                        onRetryFailedMessage = onRetryFailedMessage,
                        onDismissFailedPrompt = onDismissFailedPrompt
                    )
                }

                if (isAiAvailable && (hasPendingPrompt || hasFailedPrompt || isAiLoading || isImportInProgress)) {
                    val blockedExplanation = when {
                        isImportInProgress -> stringResource(R.string.ai_mentor_send_blocked_import)
                        hasFailedPrompt -> stringResource(R.string.ai_mentor_send_blocked_failed)
                        hasPendingPrompt -> stringResource(R.string.ai_mentor_send_blocked_pending)
                        else -> stringResource(R.string.ai_mentor_send_blocked_loading)
                    }
                    Text(
                        text = blockedExplanation,
                        style = MaterialTheme.typography.labelMedium,
                        color = StatusWarning,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                            .testTag("ai_mentor_send_blocked_notice")
                    )
                }

                // Chat Input Field
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    tonalElevation = 4.dp,
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = inputText,
                            onValueChange = { inputText = it },
                            enabled = isAiAvailable,
                            placeholder = {
                                Text(
                                    stringResource(
                                        if (isAiAvailable) R.string.ai_mentor_input_placeholder
                                        else R.string.ai_mentor_input_disabled_placeholder
                                    )
                                )
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("chat_input_field"),
                            shape = RoundedCornerShape(24.dp),
                            maxLines = 3,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
                            )
                        )

                        Spacer(modifier = Modifier.width(8.dp))

                        val isSendEnabled = canSubmitNewPrompt && inputText.isNotBlank()
                        IconButton(
                            onClick = {
                                if (isSendEnabled) {
                                    val query = inputText
                                    inputText = ""
                                    onSendMessage(query)
                                    coroutineScope.launch {
                                        if (messages.isNotEmpty()) {
                                            listState.animateScrollToItem(messages.size - 1)
                                        }
                                    }
                                }
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isSendEnabled) IndigoPrimary
                                    else MaterialTheme.colorScheme.surfaceVariant
                                )
                                .testTag("send_chat_button"),
                            enabled = isSendEnabled
                        ) {
                            Icon(
                                imageVector = Icons.Default.Send,
                                contentDescription = "Send",
                                tint = if (isSendEnabled) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AiMentorUnavailableBanner(
    unavailableMessage: String,
    horizontalPadding: Dp = 16.dp
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = StatusWarning.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 6.dp)
            .testTag("ai_mentor_unavailable_banner")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = Icons.Default.CloudOff,
                contentDescription = stringResource(R.string.ai_mentor_unavailable_title),
                tint = StatusWarning,
                modifier = Modifier.size(20.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.ai_mentor_unavailable_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = StatusWarning
                )
                Text(
                    text = unavailableMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun AiMentorErrorBanner(
    errorMessage: String,
    onDismissError: () -> Unit,
    horizontalPadding: Dp = 16.dp
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = StatusCritical.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, StatusCritical.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 6.dp)
            .testTag("ai_mentor_error_banner")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.ErrorOutline,
                contentDescription = stringResource(R.string.ai_mentor_error_title),
                tint = StatusCritical,
                modifier = Modifier.size(20.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(R.string.ai_mentor_error_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = StatusCritical
                )
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            IconButton(
                onClick = onDismissError,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("ai_mentor_dismiss_error_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.ai_mentor_dismiss_error_cd),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun AiMentorFailedPromptCard(
    failedChatPrompt: String,
    isActionEnabled: Boolean,
    onRetryFailedMessage: () -> Unit,
    onDismissFailedPrompt: () -> Unit,
    horizontalPadding: Dp = 16.dp
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = StatusWarning.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 6.dp)
            .testTag("ai_mentor_failed_prompt_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.WarningAmber,
                    contentDescription = stringResource(R.string.ai_mentor_failed_cd),
                    tint = StatusWarning,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.ai_mentor_failed_status),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = StatusWarning
                )
            }
            Text(
                text = failedChatPrompt,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onDismissFailedPrompt,
                    enabled = isActionEnabled,
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("ai_mentor_discard_button")
                ) {
                    Text(stringResource(R.string.ai_mentor_action_discard))
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = onRetryFailedMessage,
                    enabled = isActionEnabled,
                    colors = ButtonDefaults.buttonColors(containerColor = IndigoPrimary),
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("ai_mentor_retry_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.ai_mentor_action_retry))
                }
            }
        }
    }
}

@Composable
private fun ActionChip(
    onClick: () -> Unit,
    enabled: Boolean,
    label: @Composable () -> Unit
) {
    SuggestionChip(
        onClick = onClick,
        enabled = enabled,
        label = label,
        shape = RoundedCornerShape(12.dp),
        colors = SuggestionChipDefaults.suggestionChipColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
        )
    )
}
