package com.krishna.apphub

import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * v95: Encrypted Gift Pass (AES-256-GCM + PBKDF2). Lets you pre-connect a secondary GitHub PAT,
 * Vercel token, and optional Render/Supabase keys for a beginner without ever sharing plain tokens
 * in chat or hardcoding them in an APK.
 */
object GiftPass {
    private const val MAGIC = "apphub-gift"
    private const val PREFIX = "APPHUB-GIFT:"

    data class Payload(
        val ghToken: String = "",
        val vercelToken: String = "",
        val vercelTeam: String = "",
        val renderKey: String = "",
        val supabaseToken: String = "",
        val beginnerMode: Boolean = true,
        val fromName: String = ""
    )

    private fun deriveKey(pin: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 100_000, 256)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES")
    }

    /** Creates an encrypted JSON envelope (also used inside the APPHUB-GIFT: text code). */
    fun createJson(p: Payload, pin: String): String {
        val plain = JSONObject()
            .put("type", MAGIC)
            .put("ghToken", p.ghToken.trim())
            .put("vercelToken", p.vercelToken.trim())
            .put("vercelTeam", p.vercelTeam.trim())
            .put("renderKey", p.renderKey.trim())
            .put("supabaseToken", p.supabaseToken.trim())
            .put("beginnerMode", p.beginnerMode)
            .put("fromName", p.fromName.trim())
            .toString()

        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(pin, salt), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))

        return JSONObject()
            .put("type", MAGIC).put("v", 1).put("enc", "aes-256-gcm")
            .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(ct, Base64.NO_WRAP))
            .toString()
    }

    fun createCode(p: Payload, pin: String): String =
        PREFIX + Base64.encodeToString(createJson(p, pin).toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    /** Accepts either an APPHUB-GIFT:... text code or the raw JSON file content. */
    fun parse(raw: String, pin: String): Payload? {
        return try {
            val trimmed = raw.trim()
            val jsonText = if (trimmed.startsWith(PREFIX, ignoreCase = true)) {
                String(Base64.decode(trimmed.substring(PREFIX.length).trim(), Base64.DEFAULT), Charsets.UTF_8)
            } else trimmed
            val env = JSONObject(jsonText)
            if (env.optString("type") != MAGIC || env.optString("enc") != "aes-256-gcm") return null
            val salt = Base64.decode(env.getString("salt"), Base64.NO_WRAP)
            val iv = Base64.decode(env.getString("iv"), Base64.NO_WRAP)
            val ct = Base64.decode(env.getString("data"), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, deriveKey(pin, salt), GCMParameterSpec(128, iv))
            val o = JSONObject(String(cipher.doFinal(ct), Charsets.UTF_8))
            if (o.optString("type") != MAGIC) return null
            Payload(
                ghToken = o.optString("ghToken"),
                vercelToken = o.optString("vercelToken"),
                vercelTeam = o.optString("vercelTeam"),
                renderKey = o.optString("renderKey"),
                supabaseToken = o.optString("supabaseToken"),
                beginnerMode = o.optBoolean("beginnerMode", true),
                fromName = o.optString("fromName")
            )
        } catch (_: Exception) { null }
    }
}

/** v95: Settings > Gift Pass. Redeem a Gift Pass to auto-connect tools, or create an encrypted one for a friend. */
@Composable fun GiftPassScreen(vm: HubVM, nav: NavHostController) {
    val ctx = LocalContext.current
    var mode by remember { mutableStateOf(if (vm.login.isBlank()) 0 else 1) }   // 0 = Redeem, 1 = Create

    // Redeem state
    var redeemCode by remember { mutableStateOf("") }
    var redeemPin by remember { mutableStateOf("") }
    val pickGiftFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val txt = runCatching { ctx.contentResolver.openInputStream(uri)!!.use { String(it.readBytes()) } }.getOrNull()
            if (txt != null) { redeemCode = txt.trim(); vm.toast("Gift file loaded — enter the PIN") }
            else vm.toast("Could not read file")
        }
    }

    // Create state
    var ghToken by remember { mutableStateOf("") }
    var vercelToken by remember { mutableStateOf("") }
    var vercelTeam by remember { mutableStateOf("") }
    var renderKey by remember { mutableStateOf("") }
    var fromName by remember { mutableStateOf(vm.login) }
    var startBeginner by remember { mutableStateOf(true) }
    var createPin by remember { mutableStateOf("") }
    var generatedCode by remember { mutableStateOf("") }
    var generatedJson by remember { mutableStateOf("") }

    val saveGiftFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null && generatedJson.isNotBlank()) {
            val ok = runCatching { ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(generatedJson.toByteArray()) } }.isSuccess
            vm.toast(if (ok) "Gift Pass file saved" else "Could not save file")
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Header("Gift Pass", nav)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = mode == 0, onClick = { mode = 0; vm.giftMsg = "" }, label = { Text("Redeem", fontSize = 12.sp) })
            FilterChip(selected = mode == 1, onClick = { mode = 1; vm.giftMsg = "" }, label = { Text("Create Gift", fontSize = 12.sp) })
        }

        if (mode == 0) {
            Text("Got a Gift Pass from a friend? Paste the APPHUB-GIFT code or pick the gift file, enter the PIN, and your tools will connect automatically.", fontSize = 12.sp, color = Muted)
            Panel {
                Text("Redeem Gift Pass", fontWeight = FontWeight.Bold)
                OutlinedTextField(redeemCode, { redeemCode = it }, label = { Text("Gift code (APPHUB-GIFT:...)") }, minLines = 2, maxLines = 4, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                Spacer(Modifier.height(6.dp))
                OutlinedButton({ pickGiftFile.launch(arrayOf("application/json", "text/plain", "*/*")) }, Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.FolderOpen, null, Modifier.size(16.dp)); Text(" Pick gift file", fontSize = 12.sp)
                }
                OutlinedTextField(redeemPin, { redeemPin = it }, label = { Text("PIN / Passphrase") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                if (vm.giftMsg.isNotBlank()) Text(vm.giftMsg, Modifier.padding(top = 6.dp), fontSize = 12.sp, color = Amber)
                Spacer(Modifier.height(8.dp))
                BigButton(if (vm.giftBusy) "Connecting…" else "Activate Gift Pass", Icons.Default.CardGiftcard) {
                    if (!vm.giftBusy) vm.redeemGiftPass(redeemCode, redeemPin) {
                        redeemCode = ""; redeemPin = ""
                        nav.navigate("dash") { popUpTo("dash") { inclusive = true } }
                    }
                }
            }
        } else {
            Text("Create an encrypted Gift Pass on your phone using a secondary GitHub PAT and Vercel token. Tokens are encrypted with your PIN using AES-256-GCM.", fontSize = 12.sp, color = Muted)
            Panel {
                Text("Tokens to include", fontWeight = FontWeight.Bold)
                OutlinedTextField(ghToken, { ghToken = it }, label = { Text("GitHub PAT (secondary account)") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                OutlinedTextField(vercelToken, { vercelToken = it }, label = { Text("Vercel token (optional)") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                if (vercelToken.isNotBlank()) {
                    OutlinedTextField(vercelTeam, { vercelTeam = it }, label = { Text("Vercel Team ID (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                }
                OutlinedTextField(renderKey, { renderKey = it }, label = { Text("Render API key (optional)") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                OutlinedTextField(fromName, { fromName = it }, label = { Text("Your name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    HubSwitch(startBeginner, { startBeginner = it })
                    Text("  Start in Beginner Mode", fontSize = 12.sp)
                }
                OutlinedTextField(createPin, { createPin = it }, label = { Text("PIN / Passphrase (min 4 chars)") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                Spacer(Modifier.height(8.dp))
                BigButton("Generate Gift Pass", Icons.Default.Lock) {
                    when {
                        ghToken.isBlank() && vercelToken.isBlank() && renderKey.isBlank() -> vm.toast("Enter at least one token")
                        createPin.trim().length < 4 -> vm.toast("PIN must be at least 4 characters")
                        else -> {
                            val payload = GiftPass.Payload(ghToken, vercelToken, vercelTeam, renderKey, "", startBeginner, fromName)
                            generatedJson = GiftPass.createJson(payload, createPin.trim())
                            generatedCode = GiftPass.createCode(payload, createPin.trim())
                            vm.toast("Gift Pass created")
                        }
                    }
                }
            }
            if (generatedCode.isNotBlank()) {
                Panel(border = Green.copy(alpha = 0.6f)) {
                    Text("Gift Pass ready", fontWeight = FontWeight.Bold, color = Green)
                    Text("Send this code or file + the PIN separately. Never use your main personal GitHub token.", fontSize = 12.sp, color = Muted)
                    Spacer(Modifier.height(6.dp))
                    Mono(generatedCode.take(90) + "…", color = Cyan)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button({ vm.copy(generatedCode) }, Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = Green, contentColor = onFill(Green))) {
                            Icon(Icons.Default.ContentCopy, null, Modifier.size(16.dp)); Text(" Copy code", fontSize = 12.sp)
                        }
                        OutlinedButton({ saveGiftFile.launch("apphub-gift-pass.json") }, Modifier.weight(1f)) {
                            Icon(Icons.Default.Save, null, Modifier.size(16.dp)); Text(" Save file", fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
