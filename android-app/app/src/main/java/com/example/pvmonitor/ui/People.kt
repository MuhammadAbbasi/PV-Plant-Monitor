package com.example.pvmonitor.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.ApiResult
import com.example.pvmonitor.data.Me
import com.example.pvmonitor.data.Person
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Who is signed in and what they may do. Until the server has answered it is the full access the shared login
 * has; the server checks every request itself, so this only decides which buttons are shown.
 */
object Account {
    var me by mutableStateOf(Me())
}

private val PERMS = listOf(
    "plan" to "Plan, assign and delete work",
    "alerts" to "Mark alerts as done or later",
    "read" to "Ask the plant for a reading now",
)

/** Admins: the accounts, and what each technician is allowed to do. */
@Composable
fun PeopleCard(api: Api) {
    var people by remember { mutableStateOf<List<Person>?>(null) }
    var editing by remember { mutableStateOf<Person?>(null) }    // no user name: a new account
    LaunchedEffect(Unit) { (api.people() as? ApiResult.Ok)?.let { people = it.value.users } }
    editing?.let { person -> PersonDialog(api, person, onDismiss = { editing = null }) { people = it; editing = null } }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    PlainCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("People", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = { editing = Person() }) { Text("Add") }
        }
        val list = people
        when {
            list == null -> Text("Loading", style = MaterialTheme.typography.bodySmall, color = quiet)
            list.isEmpty() -> Text(
                "Everyone uses the shared login, with full access. Add a person to give them their own account.",
                style = MaterialTheme.typography.bodySmall, color = quiet,
            )
        }
        for (p in list.orEmpty()) {
            Column(Modifier.fillMaxWidth().clickable { editing = p }.padding(vertical = 8.dp)) {
                Text(p.name)
                val may = when {
                    p.disabled -> "account off"
                    p.role == "admin" -> "admin"
                    p.perms.isEmpty() -> "technician · monitoring and own tasks"
                    else -> "technician · " + PERMS.filter { it.first in p.perms }.joinToString(", ") { it.first }
                }
                Text("${p.username} · $may", style = MaterialTheme.typography.bodySmall, color = quiet)
            }
        }
    }
}

@Composable
private fun PersonDialog(api: Api, person: Person, onDismiss: () -> Unit, onSaved: (List<Person>) -> Unit) {
    val new = person.username.isEmpty()
    val scope = rememberCoroutineScope()
    var username by rememberSaveable { mutableStateOf(person.username) }
    var name by rememberSaveable { mutableStateOf(if (new) "" else person.name) }
    var password by rememberSaveable { mutableStateOf("") }
    var admin by rememberSaveable { mutableStateOf(person.role == "admin") }
    var perms by rememberSaveable { mutableStateOf(person.perms) }
    var disabled by rememberSaveable { mutableStateOf(person.disabled) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    fun save() {
        saving = true
        scope.launch {
            val result = api.savePerson(buildJsonObject {
                put("username", username.trim().lowercase())
                if (name.isNotBlank()) put("name", name.trim())
                if (password.isNotEmpty()) put("password", password)
                put("role", if (admin) "admin" else "technician")
                putJsonArray("perms") { for (p in perms) add(JsonPrimitive(p)) }
                put("disabled", disabled)
            })
            when (result) {
                is ApiResult.Ok -> onSaved(result.value.users)
                is ApiResult.Failed -> error = result.message
                else -> error = "Not saved. Check the connection and try again."
            }
            saving = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (new) "Add a person" else person.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (new) OutlinedTextField(username, { username = it.take(30) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("User name") }, supportingText = { Text("What they type to sign in: small letters and digits") })
                OutlinedTextField(name, { name = it.take(60) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name") })
                OutlinedTextField(password, { password = it.take(100) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(if (new) "Password" else "New password (optional)") },
                    supportingText = { Text("At least 8 characters") }, visualTransformation = PasswordVisualTransformation())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !admin, onClick = { admin = false }, label = { Text("Technician") })
                    FilterChip(selected = admin, onClick = { admin = true }, label = { Text("Admin") })
                }
                if (admin) {
                    Text("Full access, and manages people.", style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("Sees the plants and the tasks assigned to them. Also allowed:", style = MaterialTheme.typography.bodySmall)
                    for ((key, label) in PERMS) Toggle(label, key in perms) { on -> perms = if (on) perms + key else perms - key }
                }
                if (!new) Toggle("Account off (cannot sign in)", disabled) { disabled = it }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = ::save, enabled = !saving) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onChange)
    }
}
