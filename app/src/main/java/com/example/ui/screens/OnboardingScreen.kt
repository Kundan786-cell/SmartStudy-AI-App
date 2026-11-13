package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.UserProfileEntity
import com.example.ui.theme.CyanSecondary
import com.example.ui.theme.IndigoPrimary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingScreen(
    initialProfile: UserProfileEntity? = null,
    onComplete: (
        name: String,
        grade: String,
        stream: String,
        targetExams: List<String>,
        targetYear: Int,
        dailyHours: Float,
        coaching: String
    ) -> Unit
) {
    var name by remember(initialProfile) {
        mutableStateOf(
            initialProfile?.displayName?.takeIf { it != "Aspirant" && it != "Student" } ?: ""
        )
    }
    var selectedGrade by remember(initialProfile) { mutableStateOf(initialProfile?.grade ?: "12") }
    var selectedStream by remember(initialProfile) { mutableStateOf(initialProfile?.stream ?: "PCM") }
    val selectedExams = remember(initialProfile) {
        mutableStateListOf<String>().apply {
            val existing = initialProfile?.targetExams
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            if (existing.isNotEmpty()) addAll(existing) else addAll(listOf("JEE_MAIN", "CBSE"))
        }
    }
    var selectedYear by remember(initialProfile) { mutableIntStateOf(initialProfile?.targetYear ?: 2026) }
    var coachingName by remember(initialProfile) {
        mutableStateOf(initialProfile?.schoolOrCoaching ?: "Self-Study / Coaching")
    }
    var dailyHours by remember(initialProfile) { mutableFloatStateOf(initialProfile?.dailyTargetHours ?: 6.5f) }

    val grades = listOf("11" to "Class 11", "12" to "Class 12", "Dropper" to "Dropper / Repeater")
    val streams = listOf("PCM" to "Physics, Chem, Maths", "PCB" to "Physics, Chem, Biology", "PCMB" to "All 4 Subjects")
    val examOptions = listOf("JEE_MAIN" to "JEE Main", "JEE_ADVANCED" to "JEE Advanced", "NEET" to "NEET UG", "CBSE" to "CBSE Boards")
    val years = listOf(2026, 2027, 2028)

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .testTag("onboarding_screen")
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(16.dp))

            // Hero Brand Badge
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(listOf(IndigoPrimary, CyanSecondary))
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.School,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(38.dp)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "Welcome to SmartStudy AI",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Text(
                text = "Personalized study engine for CBSE 11-12, JEE & NEET Aspirants",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp, bottom = 24.dp)
            )

            // Step 1: Student Name & Coaching
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Your Name or Aspirant Alias") },
                placeholder = { Text("e.g. Aryan Sharma") },
                leadingIcon = { Icon(Icons.Default.Person, contentDescription = null) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("name_input"),
                shape = RoundedCornerShape(14.dp)
            )

            Spacer(modifier = Modifier.height(12.dp))

            OutlinedTextField(
                value = coachingName,
                onValueChange = { coachingName = it },
                label = { Text("School / Coaching Institute") },
                placeholder = { Text("e.g. Allen, FIITJEE, or Self-Study") },
                leadingIcon = { Icon(Icons.Default.Apartment, contentDescription = null) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("coaching_input"),
                shape = RoundedCornerShape(14.dp)
            )

            Spacer(modifier = Modifier.height(20.dp))

            // Step 2: Grade Selection
            Text(
                text = "Current Academic Grade",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                grades.forEach { (gradeKey, label) ->
                    val isSelected = selectedGrade == gradeKey
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (isSelected) IndigoPrimary.copy(alpha = 0.2f)
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                            )
                            .border(
                                1.5.dp,
                                if (isSelected) IndigoPrimary else Color.Transparent,
                                RoundedCornerShape(12.dp)
                            )
                            .clickable { selectedGrade = gradeKey }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            color = if (isSelected) IndigoPrimary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Step 3: Stream Selection
            Text(
                text = "Study Stream",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                streams.forEach { (streamKey, desc) ->
                    val isSelected = selectedStream == streamKey
                    Card(
                        onClick = { selectedStream = streamKey },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) IndigoPrimary.copy(alpha = 0.15f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                        ),
                        border = if (isSelected) CardDefaults.outlinedCardBorder().copy(brush = Brush.linearGradient(listOf(IndigoPrimary, CyanSecondary))) else null
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = isSelected,
                                onClick = { selectedStream = streamKey }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(
                                    text = streamKey,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = desc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Step 4: Target Exams Multi-select
            Text(
                text = "Target Exams",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                examOptions.forEach { (examKey, label) ->
                    val isSelected = selectedExams.contains(examKey)
                    FilterChip(
                        selected = isSelected,
                        onClick = {
                            if (isSelected) {
                                if (selectedExams.size > 1) selectedExams.remove(examKey)
                            } else {
                                selectedExams.add(examKey)
                            }
                        },
                        label = { Text(label, fontSize = 12.sp) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Step 5: Target Year
            Text(
                text = "Target Exam Year",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                years.forEach { year ->
                    val isSelected = selectedYear == year
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (isSelected) CyanSecondary.copy(alpha = 0.2f)
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                            )
                            .border(
                                1.5.dp,
                                if (isSelected) CyanSecondary else Color.Transparent,
                                RoundedCornerShape(12.dp)
                            )
                            .clickable { selectedYear = year }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = year.toString(),
                            fontWeight = FontWeight.Bold,
                            color = if (isSelected) CyanSecondary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Step 6: Daily Target Study Hours
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Daily Self-Study Target",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "${String.format("%.1f", dailyHours)} Hours / day",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = IndigoPrimary
                )
            }
            Slider(
                value = dailyHours,
                onValueChange = { dailyHours = it },
                valueRange = 4.0f..14.0f,
                steps = 19,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("study_hours_slider")
            )

            Spacer(modifier = Modifier.height(28.dp))

            // Launch CTA Button
            Button(
                onClick = {
                    onComplete(
                        name,
                        selectedGrade,
                        selectedStream,
                        selectedExams.toList(),
                        selectedYear,
                        dailyHours,
                        coachingName
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .testTag("launch_command_center_button"),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = IndigoPrimary)
            ) {
                Icon(Icons.Default.RocketLaunch, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Launch Study Command Center",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}
