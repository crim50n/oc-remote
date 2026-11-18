package dev.minios.ocremote.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.FeatureAvailability

@Composable
fun ApiFeatureMessage(availability: FeatureAvailability) {
    val label = when (availability) {
        FeatureAvailability.UNSUPPORTED -> R.string.api_feature_unsupported
        FeatureAvailability.DISABLED -> R.string.api_feature_disabled
        FeatureAvailability.RESTRICTED -> R.string.api_feature_restricted
        FeatureAvailability.SERVICE_UNAVAILABLE -> R.string.api_feature_service_unavailable
        FeatureAvailability.AUTHENTICATION_REQUIRED -> R.string.api_feature_authentication
        FeatureAvailability.NETWORK_UNAVAILABLE -> R.string.api_feature_network
        FeatureAvailability.RESOURCE_NOT_FOUND -> R.string.api_feature_missing_resource
        else -> return
    }
    Text(stringResource(label), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}
