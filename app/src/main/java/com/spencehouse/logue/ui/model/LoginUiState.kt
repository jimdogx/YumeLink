package com.spencehouse.logue.ui.model

import com.spencehouse.logue.service.AppError

data class LoginUiState(
    val username: String = "",
    val password: String = "",
    val isLoading: Boolean = false,
    val error: AppError? = null,
    val loginSuccess: Boolean = false
)
