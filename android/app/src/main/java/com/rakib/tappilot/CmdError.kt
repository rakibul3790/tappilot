package com.rakib.tappilot

/** An error that goes back to the AI as {code, message}. */
class CmdError(val code: String, override val message: String) : Exception(message)
