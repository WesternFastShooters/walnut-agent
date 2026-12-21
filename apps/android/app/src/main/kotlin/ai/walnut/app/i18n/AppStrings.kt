package ai.walnut.app.i18n

import android.content.Context
import androidx.annotation.StringRes

object AppStrings {
    const val APP_NAME = "Walnut"

    fun get(ctx: Context, @StringRes id: Int): String = ctx.getString(id)

    fun get(ctx: Context, @StringRes id: Int, vararg args: Any): String = ctx.getString(id, *args)
}
