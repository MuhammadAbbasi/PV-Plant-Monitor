package com.example.pvmonitor.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.pvmonitor.R
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.ApiResult
import com.example.pvmonitor.data.DEFAULT_BASE_URL
import com.example.pvmonitor.data.Session
import kotlinx.coroutines.launch

/** Keeps an in-flight sign-in (and its result) across rotation. */
class LoginViewModel : ViewModel() {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var done by mutableStateOf(false)
        private set

    fun signIn(api: Api, user: String, pass: String) {
        if (busy) return
        busy = true
        error = null
        viewModelScope.launch {
            when (val result = api.login(user, pass)) {
                is ApiResult.Ok -> done = true
                ApiResult.Unauthorized -> error = "Wrong username or password"
                is ApiResult.Locked -> error = result.message
                is ApiResult.Failed -> error = "Can't reach the server. Check your connection."
            }
            busy = false
        }
    }
}

@Composable
fun LoginScreen(session: Session, notice: String?, onSignedIn: () -> Unit, modifier: Modifier = Modifier) {
    var user by rememberSaveable { mutableStateOf("") }
    var pass by rememberSaveable { mutableStateOf("") }
    var server by rememberSaveable { mutableStateOf(session.baseUrl) }
    var showPass by rememberSaveable { mutableStateOf(false) }
    var advanced by rememberSaveable { mutableStateOf(session.baseUrl != DEFAULT_BASE_URL) } // another server is never hidden
    val vm = viewModel<LoginViewModel>()
    val busy = vm.busy
    val error = vm.error
    LaunchedEffect(vm.done) { if (vm.done) onSignedIn() }
    val canSubmit = !busy && user.isNotBlank() && pass.isNotEmpty()

    fun signIn() {
        if (!canSubmit) return
        session.baseUrl = server
        vm.signIn(Api(session), user.trim(), pass)
    }

    Column(
        modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painterResource(R.drawable.ic_launcher_foreground), contentDescription = null,
            Modifier.size(80.dp).background(colorResource(R.color.ic_launcher_background), RoundedCornerShape(20.dp)),
        )
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
        OutlinedTextField(
            value = user,
            onValueChange = { user = it },
            label = { Text("Username") },
            singleLine = true,
            enabled = !busy,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = pass,
            onValueChange = { pass = it },
            label = { Text("Password") },
            singleLine = true,
            enabled = !busy,
            visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { signIn() }),
            trailingIcon = {
                TextButton(
                    onClick = { showPass = !showPass },
                    modifier = Modifier.semantics {
                        contentDescription = if (showPass) "Hide password" else "Show password"
                    },
                ) { Text(if (showPass) "Hide" else "Show") }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = { signIn() }, enabled = canSubmit, modifier = Modifier.fillMaxWidth()) {
            if (busy) CircularProgressIndicator(
                Modifier.size(20.dp).semantics { contentDescription = "Signing in" }, strokeWidth = 2.dp,
            )
            else Text("Sign in")
        }
        (error ?: notice)?.let {
            Text(
                it,
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        TextButton(onClick = { advanced = !advanced }) { Text("Advanced") }
        if (advanced) {
            OutlinedTextField(
                value = server,
                onValueChange = { server = it },
                label = { Text("Server address") },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
