package com.example.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.drive.GoogleDriveAuthManager

private const val DRIVE_API_CONSOLE_URL =
    "https://console.cloud.google.com/apis/library/drive.googleapis.com?project=gen-lang-client-0589673842"
private const val CREDENTIALS_CONSOLE_URL =
    "https://console.cloud.google.com/apis/credentials?project=gen-lang-client-0589673842"

@Composable
fun DriveSetupChecklist(
    errorMessage: String?,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val packageName = context.packageName
    val sha1 = remember(context) { GoogleDriveAuthManager.readAppSigningSha1(context) }
    var expanded by remember(errorMessage) { mutableStateOf(!errorMessage.isNullOrBlank()) }

    fun copyText(label: String, value: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, value))
        onShowMessage("Copied $label.")
    }

    fun openUrl(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            context.startActivity(intent)
        } catch (_: Exception) {
            onShowMessage("Could not open browser. Visit console.cloud.google.com manually.")
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        if (!errorMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
        TextButton(
            onClick = { expanded = !expanded },
            modifier = Modifier.testTag("toggle_drive_setup_checklist_button")
        ) {
            Text(if (expanded) "Hide One-Time Console Setup" else "One-Time Console Setup Guide")
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
        }

        AnimatedVisibility(visible = expanded) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Google requires one-time registration in Cloud Console before silent background uploads are allowed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    ChecklistStep(
                        number = "1",
                        title = "Enable Google Drive API",
                        description = "Open the API Library and tap Enable for project gen-lang-client-0589673842."
                    ) {
                        OutlinedButton(
                            onClick = { openUrl(DRIVE_API_CONSOLE_URL) },
                            modifier = Modifier.testTag("open_drive_api_console_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Open Drive API")
                        }
                    }

                    ChecklistStep(
                        number = "2",
                        title = "Create Android OAuth Client",
                        description = "Under Credentials, choose OAuth client ID → Android and paste both values below."
                    ) {
                        CopyableValueRow(
                            label = "Package",
                            value = packageName,
                            testTag = "copy_drive_package_button",
                            onCopy = { copyText("Package Name", packageName) }
                        )
                        if (!sha1.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            CopyableValueRow(
                                label = "SHA-1",
                                value = sha1,
                                testTag = "copy_drive_sha1_button",
                                onCopy = { copyText("SHA-1", sha1) }
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedButton(
                            onClick = { openUrl(CREDENTIALS_CONSOLE_URL) },
                            modifier = Modifier.testTag("open_credentials_console_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Open Credentials")
                        }
                    }

                    ChecklistStep(
                        number = "3",
                        title = "Allow your Gmail & Drive scope",
                        description = "On the OAuth consent screen, add your Gmail under Test users (if in Testing) and include the drive.file scope."
                    ) {
                        CopyableValueRow(
                            label = "Scope",
                            value = GoogleDriveAuthManager.DRIVE_FILE_SCOPE,
                            testTag = "copy_drive_scope_button",
                            onCopy = { copyText("Drive Scope", GoogleDriveAuthManager.DRIVE_FILE_SCOPE) }
                        )
                    }

                    ChecklistStep(
                        number = "4",
                        title = "Tap Connect Google Drive",
                        description = "Approve once. Future uploads run silently on live internet and local files delete only after verified byte-size match."
                    )
                }
            }
        }
    }
}

@Composable
private fun ChecklistStep(
    number: String,
    title: String,
    description: String,
    extra: (@Composable () -> Unit)? = null
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.small
            ) {
                Text(
                    text = number,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (extra != null) {
            Spacer(modifier = Modifier.height(6.dp))
            extra()
        }
    }
}

@Composable
private fun CopyableValueRow(
    label: String,
    value: String,
    testTag: String,
    onCopy: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 6.dp)
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            IconButton(
                onClick = onCopy,
                modifier = Modifier.testTag(testTag)
            ) {
                Icon(
                    imageVector = Icons.Outlined.ContentCopy,
                    contentDescription = "Copy $label",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
