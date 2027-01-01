// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class WhispRouteTest {
    @Test
    fun typedRoutesRoundTripWithSpecialCharacters() {
        val original =
            listOf<WhispRoute>(
                WhispRoute.Library,
                WhispRoute.Sources,
                WhispRoute.Settings,
                WhispRoute.Detail("work|with|pipes"),
                WhispRoute.AsmrOne("source|id", "va", "声优"),
                WhispRoute.AsmrPreview("source|id", 123456L),
                WhispRoute.Dlsite("dlsite-src"),
                WhispRoute.DlsiteWork("dlsite-src", "RJ00000001"),
                WhispRoute.Storage,
                WhispRoute.Player,
            )
        val encoded = original.map { Json.encodeToString(WhispRoute.serializer(), it) }
        val restored = encoded.map { Json.decodeFromString(WhispRoute.serializer(), it) }
        assertEquals(original, restored)
    }

    @Test
    fun navigatorDeduplicatesNonAdjacentRoutesOnPushAndPushToTab() {
        val libStack =
            androidx.navigation3.runtime.NavBackStack<androidx.navigation3.runtime.NavKey>(
                WhispRoute.Library,
            )
        val srcStack =
            androidx.navigation3.runtime.NavBackStack<androidx.navigation3.runtime.NavKey>(
                WhispRoute.Sources,
            )
        val setStack =
            androidx.navigation3.runtime.NavBackStack<androidx.navigation3.runtime.NavKey>(
                WhispRoute.Settings,
            )
        val callback =
            object : androidx.activity.OnBackPressedCallback(false) {
                override fun handleOnBackPressed() {}
            }
        val nav =
            WhispNavigator(
                tabStacks = listOf(libStack, srcStack, setStack),
                activeTabState = androidx.compose.runtime.mutableIntStateOf(0),
                tabReselectStates =
                    listOf(
                        androidx.compose.runtime.mutableIntStateOf(0),
                        androidx.compose.runtime.mutableIntStateOf(0),
                        androidx.compose.runtime.mutableIntStateOf(0),
                    ),
                backFallback = callback,
            )

        nav.push(WhispRoute.Detail("A"))
        nav.push(WhispRoute.Detail("B"))
        nav.push(WhispRoute.Detail("A"))
        assertEquals(
            listOf(WhispRoute.Library, WhispRoute.Detail("B"), WhispRoute.Detail("A")),
            libStack.toList(),
        )

        nav.pushToTab(2, WhispRoute.Storage)
        nav.push(WhispRoute.Player)
        nav.pushToTab(2, WhispRoute.Storage)
        assertEquals(
            listOf(WhispRoute.Settings, WhispRoute.Player, WhispRoute.Storage),
            setStack.toList(),
        )
    }
}
