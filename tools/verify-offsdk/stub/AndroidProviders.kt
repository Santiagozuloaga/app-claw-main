package android.provider

import android.content.ContentResolver
import android.net.Uri

object CalendarContract {
    object Events {
        val CONTENT_URI: Uri = Uri.parse("content://com.android.calendar/events")
        const val TITLE = "title"
        const val DESCRIPTION = "description"
        const val EVENT_LOCATION = "eventLocation"
    }
}

object ContactsContract {
    object RawContacts {
        const val CONTENT_TYPE = "vnd.android.cursor.dir/raw_contact"
    }

    object Intents {
        object Insert {
            const val NAME = "name"
            const val PHONE = "phone"
            const val EMAIL = "email"
        }
    }
}

object MediaStore {
    const val INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH = "android.media.action.MEDIA_PLAY_FROM_SEARCH"
    const val EXTRA_MEDIA_FOCUS = "android.intent.extra.media_focus"
}

object Settings {
    const val ACTION_WIFI_SETTINGS = "android.settings.WIFI_SETTINGS"

    object Secure {
        fun getString(resolver: ContentResolver, name: String): String? = null
    }
}
