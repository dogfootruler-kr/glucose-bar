package co.dnk.glucosebar

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/** A photo ready to send: shown on screen, and as base64 JPEG for the server. */
private class MealPhoto(val image: ImageBitmap, val jpeg: String)

/** JPEG, longest side at most 1568 px (what the API uses anyway). */
private suspend fun mealPhoto(source: ImageDecoder.Source): MealPhoto? = withContext(Dispatchers.Default) {
    runCatching {
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val scale = minOf(1f, 1568f / maxOf(info.size.width, info.size.height))
            decoder.setTargetSize((info.size.width * scale).roundToInt(), (info.size.height * scale).roundToInt())
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
        MealPhoto(bitmap.asImageBitmap(), Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
    }.getOrNull()
}

/** Adds a meal, insulin or exercise entry, or changes an existing one. */
@Composable
fun EntryEditor(nav: Nav, screen: Screen.Entry) {
    val id = screen.id ?: return EntryForm(nav, null, screen.start?.let { Instant.ofEpochSecond(it) }, screen.minutes)
    val data by Store.data.collectAsState()
    // Kept as it was when editing started. After Android closed the app, it's there once the entries are loaded.
    val opened = remember(id) { arrayOfNulls<GlucoseEvent>(1) }
    val existing = opened[0] ?: data.entry(id)?.also { opened[0] = it }
    if (existing != null) EntryForm(nav, existing)
    else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Loading…") }
}

/** What to say when saving failed. If the answer got lost, the entry may be there, and adding it again would log a dose twice. */
fun saveProblem(e: IOException): String {
    val neverSent = e is ServerError || e is ConnectException || e is UnknownHostException || e is NoRouteToHostException ||
        e.message.orEmpty().startsWith("failed to connect", ignoreCase = true)
    return if (neverSent) "Not saved: ${e.message}" else "The server didn't answer, so this may have been saved. Check the journal before trying again."
}

private fun Double?.asText() = this?.let { formatUnits(it) }.orEmpty()
private const val MAX_CALORIES = 10_000.0
private const val MAX_GRAMS = 1000.0

private val EstimateSaver = Saver<MealEstimate?, String>(
    save = { it?.let { e -> Store.json.encodeToString(MealEstimate.serializer(), e) } },
    restore = { Store.json.decodeFromString(MealEstimate.serializer(), it) },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EntryForm(nav: Nav, existing: GlucoseEvent?, workoutStart: Instant? = null, workoutMinutes: Int? = null) {
    val data by Store.data.collectAsState()
    val settings by Store.settings.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Saveable, so an entry being written survives Android closing the app in the background, as it may with the camera open.
    var kind by rememberSaveable { mutableStateOf(existing?.kind ?: if (workoutStart != null) "exercise" else "meal") }
    var time by rememberSaveable { mutableStateOf(existing?.timestamp ?: workoutStart ?: Instant.now()) }
    var timeChanged by rememberSaveable { mutableStateOf(workoutStart != null) }
    var note by rememberSaveable { mutableStateOf(existing?.note.orEmpty()) }
    // meal
    var photo by remember { mutableStateOf<MealPhoto?>(null) }
    var photoSaved by rememberSaveable { mutableStateOf(false) }
    val photoFile = remember { File(context.cacheDir, "photos/draft.jpg").apply { parentFile?.mkdirs() } }
    var keepsPhoto by rememberSaveable { mutableStateOf(existing?.photo != null) }
    var carbs by rememberSaveable { mutableStateOf(existing?.carbs.asText()) }
    var calories by rememberSaveable { mutableStateOf(existing?.calories.asText()) }
    var protein by rememberSaveable { mutableStateOf(existing?.protein.asText()) }
    var fat by rememberSaveable { mutableStateOf(existing?.fat.asText()) }
    var estimate by rememberSaveable(stateSaver = EstimateSaver) { mutableStateOf(existing?.estimate) }
    var estimating by remember { mutableStateOf(false) }
    // insulin
    var units by rememberSaveable { mutableStateOf(existing?.units ?: 1.0) }
    var unitsEdited by rememberSaveable { mutableStateOf(existing != null) }
    var insulinType by rememberSaveable { mutableStateOf(existing?.insulinType ?: "rapid") }
    // exercise
    var activity by rememberSaveable { mutableStateOf(existing?.exerciseActivity ?: Activity.Walk) }
    var minutes by rememberSaveable { mutableStateOf(existing?.minutes ?: workoutMinutes?.toDouble() ?: 30.0) }
    var intensity by rememberSaveable { mutableStateOf(existing?.intensity ?: "moderate") }
    var plan by rememberSaveable { mutableStateOf(if (workoutStart != null) "done" else "now") }  // a new session is starting "now", "done" or for "later"
    // insulin logged together with a new meal
    var suggestion by remember { mutableStateOf<DoseSuggestion?>(null) }
    var suggestionCarbs by remember { mutableStateOf<Double?>(null) }  // what the suggestion is for
    var suggestionError by remember { mutableStateOf<String?>(null) }
    var checkingHistory by remember { mutableStateOf(false) }
    var historyError by remember { mutableStateOf<String?>(null) }
    var logDose by rememberSaveable { mutableStateOf(false) }
    var doseUnits by rememberSaveable { mutableStateOf(0.0) }
    var doseEdited by rememberSaveable { mutableStateOf(false) }

    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }

    val isMeal = kind == "meal"
    val isExercise = kind == "exercise"
    val startsNow = isExercise && existing == null && plan == "now"
    val carbsValue = carbs.replace(',', '.').toDoubleOrNull()
    val caloriesValue = parseAmount(calories, MAX_CALORIES)
    val proteinValue = parseAmount(protein, MAX_GRAMS)
    val fatValue = parseAmount(fat, MAX_GRAMS)
    /** Which of these were typed or changed: the server fills in the ones it isn't told. */
    val foodChanged = buildSet {
        if (calories != existing?.calories.asText()) add("calories")
        if (protein != existing?.protein.asText()) add("protein")
        if (fat != existing?.fat.asText()) add("fat")
    }
    // Exercise can be planned a few hours ahead; meals and insulin up to an hour.
    val latest = Instant.now().plusSeconds(if (isExercise) 6 * 3600L else 3600L)
    // Suggestions are for eating now, so they're hidden when logging something from earlier.
    val suggestsDose = existing == null && isMeal && abs(Duration.between(time, Instant.now()).toMinutes()) < 30
    val logsDose = existing == null && isMeal && logDose
    /** Why it can't be saved yet. */
    val missing = when (kind) {
        "meal" -> when {
            carbsValue == null && note.isBlank() && photo == null && !keepsPhoto -> "Add a description, carbs or a photo."
            carbsValue == null && carbs.isNotBlank() -> "Carbs should be a number."
            caloriesValue == null && calories.isNotBlank() -> "Calories should be a number up to ${MAX_CALORIES.toInt()}."
            proteinValue == null && protein.isNotBlank() || fatValue == null && fat.isNotBlank() -> "Protein and fat should be numbers up to ${MAX_GRAMS.toInt()}."
            logsDose && doseUnits <= 0 -> "Set the insulin units, or turn off “Also log rapid insulin”."
            else -> null
        }
        "exercise" -> if (minutes > 0) null else "Set how long it lasted."
        else -> if (units > 0) null else "Set the units, up to ${MAX_UNITS.toInt()}."
    }
    val canSave = !saving && missing == null
    val changed = timeChanged || photo != null || note.trim() != existing?.note.orEmpty() || estimate != existing?.estimate ||
        carbs != existing?.carbs.asText() || foodChanged.isNotEmpty() || keepsPhoto != (existing?.photo != null) ||
        (unitsEdited && units != (existing?.units ?: 1.0)) || insulinType != (existing?.insulinType ?: "rapid") || logDose ||
        activity != (existing?.exerciseActivity ?: Activity.Walk) || minutes != (existing?.minutes ?: 30.0) ||
        intensity != (existing?.intensity ?: "moderate")
    // A save that has started finishes even if you leave.
    fun leave() { if (changed && !saving) confirmDiscard = true else nav.back() }
    BackHandler(changed && !saving) { confirmDiscard = true }
    val open = remember { AtomicBoolean(true) }
    DisposableEffect(Unit) { onDispose { open.set(false) } }

    /** Takes a new photo, keeping a copy in case Android closes the app. */
    fun take(p: MealPhoto?) {
        photo = p
        photoSaved = false
        if (p != null) scope.launch {
            val written = withContext(Dispatchers.IO) { runCatching { photoFile.writeBytes(Base64.decode(p.jpeg, Base64.NO_WRAP)) }.isSuccess }
            if (photo === p) photoSaved = written
        }
    }
    LaunchedEffect(Unit) {
        if (photoSaved && photo == null) mealPhoto(ImageDecoder.createSource(photoFile))?.let { if (photo == null) photo = it }
    }

    LaunchedEffect(kind, plan, minutes) {
        // Until a time is picked, it follows from what's being logged.
        if (existing == null && !timeChanged) {
            time = when {
                !isExercise || plan == "now" -> Instant.now()
                plan == "done" -> Instant.now().minusSeconds((minutes * 60).toLong())
                else -> Instant.now().plusSeconds(30 * 60)
            }
        } else if (time > latest) time = Instant.now()
    }
    LaunchedEffect(suggestsDose, carbsValue, note, estimate?.description) {
        checkingHistory = false
        historyError = null
        if (suggestionCarbs != carbsValue) {
            // The old suggestion was for other carbs, so it mustn't show, or be logged, while the new one is worked out.
            suggestion = null
            suggestionError = null
            suggestionCarbs = null
            if (!doseEdited) doseUnits = 0.0
        }
        if (!suggestsDose || carbsValue == null || carbsValue <= 0) return@LaunchedEffect
        delay(400) // typing
        try {
            val s = Store.doseSuggestion(carbsValue)
            suggestion = s
            suggestionCarbs = carbsValue
            suggestionError = null
            if (!doseEdited) doseUnits = s.units
        } catch (e: IOException) {
            suggestion = null
            suggestionCarbs = null
            suggestionError = e.message
            return@LaunchedEffect
        }
        // Then the AI's adjustment for how the same food went before, which needs something to match on.
        val text = note.trim()
        if (text.isEmpty() && estimate == null) return@LaunchedEffect
        checkingHistory = true
        delay(1000) // still typing the description
        try {
            val s = Store.doseFromHistory(carbsValue, text.ifEmpty { null }, estimate?.description)
            suggestion = s
            if (!doseEdited) doseUnits = s.units
        } catch (e: IOException) {
            historyError = "Couldn't compare with past meals: ${e.message}"
        }
        checkingHistory = false
    }

    fun save() {
        saving = true
        error = null
        val dose = if (logsDose) doseUnits else 0.0
        Store.scope.launch(Dispatchers.Main) {  // not the screen's scope: leaving halfway mustn't lose the insulin of a meal
            try {
                val body = EventBody(
                    timestamp = time,
                    note = if (existing == null) note.trim().ifEmpty { null } else note.trim(),
                )
                if (existing != null) {
                    Store.updateEvent(existing.id, when (kind) {
                        "meal" -> body.copy(
                            carbs = carbsValue,
                            calories = caloriesValue.takeIf { "calories" in foodChanged },
                            protein = proteinValue.takeIf { "protein" in foodChanged },
                            fat = fatValue.takeIf { "fat" in foodChanged },
                            cleared = buildSet {
                                if (carbsValue == null) add("carbs")
                                if ("calories" in foodChanged && caloriesValue == null) add("calories")
                                if ("protein" in foodChanged && proteinValue == null) add("protein")
                                if ("fat" in foodChanged && fatValue == null) add("fat")
                            },
                            estimate = estimate.takeIf { it != existing.estimate },
                            photo = photo?.jpeg, mediaType = photo?.let { "image/jpeg" },
                            removePhoto = if (photo == null && existing.photo != null && !keepsPhoto) true else null,
                        )
                        "exercise" -> body.copy(activity = activity.raw, minutes = minutes, intensity = intensity)
                        else -> body.copy(units = units, insulinType = insulinType)
                    })
                } else {
                    Store.addEvent(when (kind) {
                        "meal" -> body.copy(kind = kind, carbs = carbsValue, estimate = estimate,
                            calories = caloriesValue, protein = proteinValue, fat = fatValue,
                            photo = photo?.jpeg, mediaType = photo?.let { "image/jpeg" })
                        "exercise" -> body.copy(kind = kind, activity = activity.raw, minutes = minutes, intensity = intensity,
                            timestamp = if (startsNow) Instant.now() else time, started = true.takeIf { startsNow })
                        else -> body.copy(kind = kind, units = units, insulinType = insulinType)
                    })
                    if (dose > 0) {
                        // The meal is saved by now, so a failure here mustn't leave the screen open to add it again.
                        try {
                            Store.addEvent(EventBody(kind = "insulin", timestamp = time, units = dose, insulinType = "rapid"))
                        } catch (e: IOException) {
                            Store.toast("The meal was saved. Insulin: ${saveProblem(e)}")
                        }
                    }
                }
                if (open.get()) nav.back()
            } catch (e: IOException) {
                val message = saveProblem(e)
                if (open.get()) error = message else Store.toast(message)
            } finally {
                saving = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (existing == null) "New entry" else "Edit ${kind}") },
                navigationIcon = { IconButton(::leave) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Cancel") } },
            )
        },
        bottomBar = {
            val label = when {
                existing != null -> "Save changes"
                isMeal -> "Add meal" + if (logsDose && doseUnits > 0) " and ${formatUnits(doseUnits)} u rapid" else ""
                isExercise -> when (plan) { "now" -> "Start "; "done" -> "Add "; else -> "Plan " } +
                    "${formatMinutes(minutes)} ${activity.label.lowercase()}"
                else -> "Add ${formatUnits(units)} u ${if (insulinType == "long") "long-acting" else "rapid"}"
            }
            SaveBar(label, error, missing, saving, canSave, ::save)
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (existing == null) {
                Segmented(listOf("meal" to "Meal", "insulin" to "Insulin", "exercise" to "Exercise"), kind) { kind = it }
            }
            when (kind) {
                "meal" -> {
                    if (existing == null && data.previousMeals.isNotEmpty()) {
                        PreviousMeals(data.previousMeals) { meal ->
                            note = meal.note.orEmpty()
                            carbs = meal.carbs.asText()
                            calories = meal.calories.asText()
                            protein = meal.protein.asText()
                            fat = meal.fat.asText()
                            estimate = meal.estimate
                            take(null)
                            error = null
                            meal.photo?.let { path ->
                                scope.launch {
                                    val bytes = Store.photoData(path) ?: return@launch
                                    val p = mealPhoto(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes)))
                                    if (note == meal.note.orEmpty() && photo == null) take(p)
                                }
                            }
                        }
                    }
                    PhotoWell(photo?.image, if (keepsPhoto) existing?.photo else null, onPhoto = { take(it) }) {
                        take(null)
                        keepsPhoto = false
                    }
                    OutlinedTextField(note, { note = it }, Modifier.fillMaxWidth(), label = { Text("Description") },
                        placeholder = { Text("e.g. Kimchi jjigae with rice") }, keyboardOptions = sentences)
                    OutlinedTextField(carbs, { carbs = it }, Modifier.fillMaxWidth(), label = { Text("Carbs") },
                        suffix = { Text("g") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumberField("Calories", "kcal", calories, Modifier.weight(1.3f)) { calories = it }
                        NumberField("Protein", "g", protein, Modifier.weight(1f)) { protein = it }
                        NumberField("Fat", "g", fat, Modifier.weight(1f)) { fat = it }
                    }
                    EstimateSection(data.aiAvailable, estimating, estimate, enabled = photo != null || note.isNotBlank()) {
                        estimating = true
                        error = null
                        scope.launch {
                            try {
                                val result = Store.estimateMeal(photo?.jpeg, note.ifBlank { null })
                                estimate = result
                                carbs = "${result.carbs.roundToInt()}"
                                calories = result.calories?.roundToInt()?.toString().orEmpty()
                                protein = result.protein?.roundToInt()?.toString().orEmpty()
                                fat = result.fat?.roundToInt()?.toString().orEmpty()
                                if (note.isBlank()) note = result.description
                            } catch (e: IOException) {
                                error = e.message
                            } finally {
                                estimating = false
                            }
                        }
                    }
                }
                "exercise" -> {
                    if (existing == null) {
                        RecentSessions(remember(data.entries) { data.recentSessions() }, activity, minutes, intensity) {
                            activity = it.exerciseActivity
                            minutes = it.minutes ?: minutes
                            intensity = it.intensity ?: intensity
                        }
                        Segmented(listOf("now" to "Starting now", "done" to "Done", "later" to "Later"), plan) { plan = it; timeChanged = false }
                    }
                    ActivityPicker(activity) { activity = it }
                    AmountField("Duration", "min", minutes, 5.0, 600.0) { minutes = it }
                    Segmented(intensities.map { it to it.capitalizedFirst() }, intensity) { intensity = it }
                    Caption(listOfNotNull(activity.example(intensity)?.let { "${it.capitalizedFirst()}." }, intensityInfo(intensity)).joinToString(" "))
                    OutlinedTextField(note, { note = it }, Modifier.fillMaxWidth(), label = { Text("Note") }, placeholder = { Text("Optional") })
                }
                else -> {
                    Segmented(listOf("rapid" to "Rapid-acting", "long" to "Long-acting"), insulinType) {
                        insulinType = it
                        // Long-acting is usually the same every day, so start from the last one.
                        if (!unitsEdited) units = if (it == "long") data.recentUnits("long").firstOrNull() ?: 1.0 else 1.0
                    }
                    RecentUnits(remember(data.entries, insulinType) { data.recentUnits(insulinType) }, units) { units = it; unitsEdited = true }
                    AmountField("Units", "u", units, 0.5, MAX_UNITS) { units = it; unitsEdited = true }
                    OutlinedTextField(note, { note = it }, Modifier.fillMaxWidth(), label = { Text("Note") }, placeholder = { Text("Optional") })
                }
            }
            if (!startsNow) TimeRow(if (isExercise) "Started".takeIf { plan == "done" } ?: "Starts" else "Time", time, latest) { time = it; timeChanged = true }
            if (isExercise && existing == null && plan != "done") {
                ExerciseCheckCard(data, settings, activity, minutes, intensity, if (startsNow) null else time)
            }
            if (isExercise && time > Instant.now()) Caption("Planned: dose suggestions and low alerts will allow for it.")

            if (isMeal && existing == null) {
                HorizontalDivider()
                Text("Rapid insulin", style = MaterialTheme.typography.titleSmall)
                data.exerciseNear(time)?.let { ex ->
                    Text(
                        if (ex.isPlanned) "${ex.title}, planned for ${formatTime(ex.timestamp)}"
                        else "${ex.title}, " + if (ex.end > Instant.now()) "in progress"
                        else "ended ${DateUtils.getRelativeTimeSpanString(ex.end.toEpochMilli())}",
                        color = Palette.exercise,
                    )
                }
                if (suggestsDose && (carbsValue ?: 0.0) > 0) {
                    val s = suggestion
                    when {
                        s != null -> DoseSuggestionView(s, carbsValue ?: 0.0, settings, checkingHistory, historyError)
                        suggestionError != null -> Caption(suggestionError!!)
                        else -> Row(verticalAlignment = Alignment.CenterVertically) {
                            Caption("Working out a dose…")
                            Spacer(Modifier.width(8.dp))
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Also log rapid insulin", Modifier.weight(1f))
                    Switch(logDose, { logDose = it })
                }
                if (logDose) {
                    AmountField("Units", "u", doseUnits, 0.5, 50.0) { doseUnits = it; doseEdited = true }
                }
                if (suggestsDose && (carbsValue ?: 0.0) > 0 && suggestion != null) {
                    Caption("An estimate from your own logs, not medical advice. Check it against what your diabetes team has told you.")
                }
            }
            if (existing != null) {
                OutlinedButton({ confirmDelete = true }) { Text("Delete…", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(if (existing == null) "Discard this entry?" else "Discard your changes?") },
            text = { Text("It hasn't been saved.") },
            confirmButton = { TextButton({ confirmDiscard = false; nav.back() }) { Text("Discard", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ confirmDiscard = false }) { Text("Keep editing") } },
        )
    }
    if (confirmDelete && existing != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this entry?") },
            text = { Text("This can't be undone.") },
            confirmButton = {
                TextButton({
                    confirmDelete = false
                    Store.deleteEvent(existing.id)
                    nav.back()
                    nav.back()
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton({ confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

private val sentences = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)

/** The button that saves, always in reach above the keyboard and saying what it will log, with any problem right above it. */
@Composable
private fun SaveBar(label: String, error: String?, missing: String?, saving: Boolean, enabled: Boolean, onSave: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (error != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Warning, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.width(6.dp))
                    Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            } else if (missing != null) {
                Caption(missing)
            }
            Button(onSave, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = enabled) {
                if (saving) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                }
                Text(label)
            }
        }
    }
}

/** Doses logged lately, to pick with a tap instead of stepping to them. */
@Composable
private fun RecentUnits(recent: List<Double>, selected: Double, onPick: (Double) -> Unit) {
    if (recent.isEmpty()) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Recent", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        recent.forEach { u -> FilterChip(u == selected, { onPick(u) }, { Text("${formatUnits(u)} u") }) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> Segmented(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, (value, label) ->
            SegmentedButton(selected == value, { onSelect(value) }, SegmentedButtonDefaults.itemShape(i, options.size), icon = {}) {
                Text(label, maxLines = 1)
            }
        }
    }
}

@Composable
fun Stepper(label: String, value: String, minus: () -> Unit, plus: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        StepButton("−", "Less: $label", minus)
        Text(value, Modifier.width(92.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center, fontWeight = FontWeight.SemiBold)
        StepButton("+", "More: $label", plus)
    }
}

private const val MAX_UNITS = 100.0

/** An amount to type, or to change with − and +. While what's typed isn't an amount up to `max`, it counts as 0. */
@Composable
private fun AmountField(label: String, unit: String, value: Double, step: Double, max: Double, onChange: (Double) -> Unit) {
    var typed by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(formatUnits(value))) }
    // The value also changes from outside (a step, a recent dose, a new suggestion): then that's what shows.
    val shown = if ((parseAmount(typed.text, max) ?: 0.0) == value) typed else TextFieldValue(formatUnits(value))
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val current by rememberUpdatedState(shown)
    LaunchedEffect(focused) {
        // Typing replaces the amount instead of adding digits to it.
        if (focused) typed = current.copy(selection = TextRange(0, current.text.length))
    }
    val focus = LocalFocusManager.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        StepButton("−", "Less: $label") { onChange(maxOf(0.0, value - step)) }
        OutlinedTextField(
            shown, { typed = it; onChange(parseAmount(it.text, max) ?: 0.0) },
            Modifier.padding(horizontal = 8.dp).width(116.dp).semantics { contentDescription = label },
            suffix = { Text(unit) }, singleLine = true, isError = parseAmount(shown.text, max) == null,
            textStyle = LocalTextStyle.current.copy(fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.Center),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }), interactionSource = interactions,
        )
        StepButton("+", "More: $label") { onChange(minOf(max, value + step)) }
    }
}

/** One step for a tap, and repeated steps while held. */
@Composable
private fun StepButton(text: String, description: String, step: () -> Unit) {
    val current by rememberUpdatedState(step)
    val haptics = LocalHapticFeedback.current
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    var repeated by remember { mutableStateOf(false) }
    LaunchedEffect(pressed) {
        if (!pressed) return@LaunchedEffect
        repeated = false
        delay(450)
        repeated = true
        while (true) {
            current()
            haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
            delay(130)
        }
    }
    OutlinedButton(
        { if (repeated) repeated = false else current() },  // letting go after holding isn't one more step
        Modifier.size(48.dp).semantics { contentDescription = description },
        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp), interactionSource = interactions,
    ) { Text(text, Modifier.clearAndSetSemantics {}) }
}

@Composable
private fun TimeRow(label: String, time: Instant, latest: Instant, onChange: (Instant) -> Unit) {
    val context = LocalContext.current
    val zone = ZoneId.systemDefault()
    val local = LocalDateTime.ofInstant(time, zone)
    fun set(t: LocalDateTime) = onChange(minOf(t.atZone(zone).toInstant(), latest))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        TextButton({
            DatePickerDialog(context, { _, y, m, d -> set(local.withYear(y).withMonth(m + 1).withDayOfMonth(d)) },
                local.year, local.monthValue - 1, local.dayOfMonth).apply { datePicker.maxDate = latest.toEpochMilli() }.show()
        }) { Text(DateTimeFormatter.ofPattern("EEE d MMM").format(local)) }
        TextButton({
            TimePickerDialog(context, { _, h, m -> set(local.withHour(h).withMinute(m)) },
                local.hour, local.minute, DateFormat.is24HourFormat(context)).show()
        }) { Text(formatTime(time)) }
    }
}

@Composable
private fun PreviousMeals(meals: List<GlucoseEvent>, onPick: (GlucoseEvent) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilledTonalButton({ open = true }) {
            Icon(Icons.Filled.History, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Same as a previous meal")
        }
        DropdownMenu(open, { open = false }) {
            meals.take(25).forEach { meal ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(meal.note ?: "Meal")
                            Caption(listOfNotNull(meal.carbs?.let { "${it.toInt()} g carbs" },
                                DateUtils.getRelativeTimeSpanString(meal.timestamp.toEpochMilli()).toString()).joinToString(" · "))
                        }
                    },
                    onClick = { open = false; onPick(meal) },
                )
            }
        }
    }
}

/** The meal photo: take one, pick one, or remove it. */
@Composable
private fun PhotoWell(image: ImageBitmap?, existing: String?, onPhoto: (MealPhoto?) -> Unit, onRemove: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cameraFile = remember { File(context.cacheDir, "photos/meal.jpg").apply { parentFile?.mkdirs() } }
    val cameraUri = remember { FileProvider.getUriForFile(context, "${context.packageName}.files", cameraFile) }
    fun load(uri: Uri) = scope.launch { onPhoto(mealPhoto(ImageDecoder.createSource(context.contentResolver, uri))) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok -> if (ok) load(cameraUri) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { load(it) } }
    val hasPhoto = image != null || existing != null

    Row(verticalAlignment = Alignment.CenterVertically) {
        val shape = RoundedCornerShape(12.dp)
        Box(
            Modifier.size(88.dp).clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).clickable { camera.launch(cameraUri) },
            contentAlignment = Alignment.Center,
        ) {
            when {
                image != null -> Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                existing != null -> Photo(existing, Modifier.fillMaxSize())
                else -> Icon(Icons.Filled.PhotoCamera, "Take a photo", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton({ camera.launch(cameraUri) }) { Icon(Icons.Filled.PhotoCamera, "Take a photo") }
                IconButton({ picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                    Icon(Icons.Filled.PhotoLibrary, "Choose a photo")
                }
                if (hasPhoto) TextButton(onRemove) { Text("Remove") }
            }
            if (!hasPhoto) Caption("Photo of the meal (optional)")
        }
    }
}

@Composable
private fun EstimateSection(aiAvailable: Boolean, estimating: Boolean, estimate: MealEstimate?, enabled: Boolean, onEstimate: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FilledTonalButton(onEstimate, enabled = aiAvailable && enabled && !estimating) {
            if (estimating) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Icon(Icons.Filled.AutoAwesome, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Estimate carbs and calories")
        }
        estimate?.let { e ->
            e.items.forEach { item ->
                Row { Text(item.name, Modifier.weight(1f)); Text(item.amounts) }
            }
            Row { Text("Confidence", Modifier.weight(1f)); Text(e.confidence.capitalizedFirst()) }
        }
        Caption(when {
            !aiAvailable -> "AI isn't set up on the server: see AI providers in the README."
            estimate?.note != null -> estimate.note
            else -> "Uses the photo and description."
        })
    }
}

@Composable
private fun ActivityPicker(selected: Activity, onSelect: (Activity) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Activity.entries.forEach { a ->
            FilterChip(a == selected, { onSelect(a) }, { Text("${a.emoji} ${a.label}") })
        }
    }
}

/** The suggested dose with how it was worked out. */
@Composable
private fun DoseSuggestionView(s: DoseSuggestion, carbs: Double, settings: Settings, checkingHistory: Boolean, historyError: String?) {
    var expanded by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Suggested dose")
                    Caption(if (s.meals < 3) "Mostly the usual rules for your ${formatUnits(s.dailyDose)} u a day, until more meals are logged"
                    else "Learned from ${s.meals} meals over ${s.days.roundToInt()} days")
                }
                Text("${formatUnits(s.units)} u" + if (s.capped == true) " (capped)" else "",
                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                    color = if (s.capped == true) Palette.high else Color.Unspecified)
            }
            s.shownAlerts.forEach { alert ->
                val color = when (alert.level) {
                    DoseAlert.Level.Danger -> Palette.low
                    DoseAlert.Level.Caution -> Palette.high
                    DoseAlert.Level.Info -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Row {
                    Icon(Icons.Filled.Warning, null, Modifier.size(18.dp), tint = color)
                    Spacer(Modifier.width(6.dp))
                    Column {
                        alert.title?.let { Text(it, color = color, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold) }
                        Text(alert.text, color = color, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            when {
                s.history != null -> Caption(s.history.reason)
                checkingHistory -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Caption("Checking how similar meals went…")
                    Spacer(Modifier.width(8.dp))
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                }
                historyError != null -> Caption(historyError)
            }
            Text(if (expanded) "Hide how it's worked out" else "How it's worked out",
                color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { expanded = !expanded }.padding(vertical = 8.dp))
            if (expanded) {
                Step("${carbs.toInt()} g at 1 u per ${formatUnits(s.periodCarbRatio)} g (${s.period})", s.carbUnits)
                s.glucose?.let {
                    Step("Now ${settings.format(it)}, target ${settings.format(s.target)}, 1 u per ${settings.format(s.sensitivity)}", s.correctionUnits)
                }
                if (s.trendUnits != 0.0) Step("Where the trend is heading in 30 min", s.trendUnits)
                if (s.activeDeducted > 0) {
                    Step("Insulin still active: ${formatUnits(s.activeInsulin)} u, less what ${s.carbsOnBoard} g still digesting needs", -s.activeDeducted)
                }
                s.exercise?.let { Step(it.label, -it.units) }
                s.history?.takeIf { it.units != 0.0 }?.let {
                    Step("How ${it.meals} similar ${if (it.meals == 1) "meal" else "meals"} went before", it.units)
                }
                HorizontalDivider()
                Row {
                    Caption("Rounded down to the nearest half unit")
                    Spacer(Modifier.weight(1f))
                    Text("${formatUnits(s.units)} u", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun Step(label: String, units: Double) {
    Row {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Text((if (units >= 0) "+" else "−") + formatUnits(abs(units)) + " u", style = MaterialTheme.typography.bodySmall)
    }
}
