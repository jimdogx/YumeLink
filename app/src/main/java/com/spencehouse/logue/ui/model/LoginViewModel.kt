package com.spencehouse.logue.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.spencehouse.logue.service.AppError
import com.spencehouse.logue.service.AuthService
import com.spencehouse.logue.service.ServerErrorParser
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class LoginViewModel @Inject constructor(
    private val authService: AuthService
) : ViewModel() {

    var uiState by mutableStateOf(LoginUiState())
        private set

    init {
        // Pre-fill credentials if available
        if(authService.isLoggedIn()) {
            uiState = uiState.copy(username = authService.sessionManager.username ?: "", password = authService.sessionManager.password ?: "")
        }
    }

    fun onUsernameChange(username: String) {
        uiState = uiState.copy(username = username, error = null)
    }

    fun onPasswordChange(password: String) {
        uiState = uiState.copy(password = password, error = null)
    }

    fun dismissError() {
        uiState = uiState.copy(error = null)
    }

    fun login() {
        if (uiState.username.isBlank() || uiState.password.isBlank()) {
            uiState = uiState.copy(
                error = AppError(
                    title = "Missing Credentials",
                    message = "Please enter both your HondaLink email address and password to sign in.",
                    isRetryable = false,
                ),
            )
            return
        }

        viewModelScope.launch {
            uiState = uiState.copy(isLoading = true, error = null)
            val result = authService.login(uiState.username, uiState.password)
            result.onSuccess {
                uiState = uiState.copy(isLoading = false, loginSuccess = true, error = null)
            }.onFailure {
                uiState = uiState.copy(
                    isLoading = false,
                    error = ServerErrorParser.fromThrowable(
                        throwable = it,
                        actionTitle = "Sign In Failed",
                        fallbackMessage = "Unable to sign in to HondaLink. Please check your credentials and try again.",
                    ),
                )
            }
        }
    }

    fun onLoginComplete() {
        uiState = uiState.copy(loginSuccess = false)
    }
}
