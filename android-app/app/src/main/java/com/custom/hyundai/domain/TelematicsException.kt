package com.custom.hyundai.domain

sealed class TelematicsException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

class AuthenticationException(
    message: String,
    cause: Throwable? = null,
) : TelematicsException(message, cause)

/**
 * Raised when Hyundai IDPConnect WAF/reCAPTCHA blocks headless login
 * and interactive WebView OAuth fallback (Flow 2B) is required.
 */
class WafOrCaptchaRequiredException(
    message: String = "Hyundai WAF/CAPTCHA challenge triggered; interactive sign-in required.",
) : TelematicsException(message)

class ConsentRequiredException(
    message: String = "Hyundai account consent required via interactive browser sign-in.",
) : TelematicsException(message)

class RateLimitExceededException(
    message: String,
    val resCode: String? = null,
) : TelematicsException(message)

class VehicleDeepSleepException(
    message: String = "Car in Deep Sleep (start engine to re-enable remote wake).",
) : TelematicsException(message)

class DeviceIdInvalidException(
    message: String = "Invalid ccsp-device-id (resCode 4002).",
) : TelematicsException(message)

class SubscriptionEntitlementException(
    message: String = "Remote command unavailable on current Bluelink plan.",
    val resCode: String? = null,
) : TelematicsException(message)

class PinVerificationException(
    message: String = "Bluelink PIN verification failed.",
) : TelematicsException(message)

class ApiResponseException(
    message: String,
    val httpCode: Int? = null,
    val resCode: String? = null,
) : TelematicsException(message)
