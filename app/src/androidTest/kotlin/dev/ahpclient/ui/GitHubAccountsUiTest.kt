package dev.ahpclient.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ahpclient.app.GitHubAccountView
import dev.ahpclient.app.HostCatalog
import dev.ahpclient.app.HostEntry
import dev.ahpclient.app.HostList
import dev.ahpclient.tunnel.TunnelInfo
import dev.ahpclient.ui.theme.AhpTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** More than one GitHub account: Settings shows them one by one, and the host sheet says whose each host is and lists a signed-out account's apart. */
@RunWith(AndroidJUnit4::class)
class GitHubAccountsUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val desk = TunnelInfo("t-desk", "usw2", "desk", 6, 1, listOf(31546))
    private val work = TunnelInfo("t-work", "usw2", "work-box", 6, 0, listOf(31546))

    private fun settings(
        signedIn: Boolean = true,
        accounts: List<GitHubAccountView> = emptyList(),
        maxAccounts: Int = 2,
        onAddAccount: (() -> Unit)? = {},
        onSignOutAccount: (String?) -> Unit = {},
        onRemoveAccount: (String?) -> Unit = {},
    ) = rule.setContent {
        AhpTheme {
            SettingsScreen(
                onBack = {}, signedIn = signedIn, onSignIn = {}, accounts = accounts, maxAccounts = maxAccounts, onAddAccount = onAddAccount,
                onSignOutAccount = onSignOutAccount, onRemoveAccount = onRemoveAccount,
            )
        }
    }

    @Test
    fun oneAccountKeepsTheSingleSignInRowAndOffersToAddAnother() {
        var added = 0
        settings(onAddAccount = { added++ })
        rule.onNodeWithTag("github_section").assertIsDisplayed()
        rule.onNodeWithTag("sign_out").assertIsDisplayed()
        rule.onNodeWithTag("add_account").performScrollTo().performClick()
        assertEquals(1, added)
    }

    @Test
    fun aShellThatAllowsOneAccountNeverOffersAnother() {
        settings(maxAccounts = 1)
        rule.onNodeWithTag("sign_out").assertIsDisplayed()
        rule.onNodeWithTag("add_account").assertDoesNotExist()
    }

    @Test
    fun notSignedInOffersNoSecondAccount() {
        settings(signedIn = false)
        rule.onNodeWithTag("sign_in").assertIsDisplayed()
        rule.onNodeWithTag("add_account").assertDoesNotExist()
    }

    @Test
    fun twoAccountsAreListedOneByOneAndTheCapHidesAdding() {
        val signedOut = mutableListOf<String?>()
        settings(
            accounts = listOf(GitHubAccountView("alice", true, renews = true), GitHubAccountView("bob", true)),
            onSignOutAccount = { signedOut += it },
        )
        rule.onNodeWithTag("github_section").assertDoesNotExist()
        rule.onNodeWithTag("account_status_alice").assertTextContains("Renews itself", substring = true)
        rule.onNodeWithTag("add_account").assertDoesNotExist()
        rule.onNodeWithTag("sign_out_bob").performClick()
        rule.onNodeWithTag("sign_out_account_dialog").assertIsDisplayed()
        rule.onNodeWithTag("sign_out_account_confirm").performClick()
        assertEquals(listOf<String?>("bob"), signedOut)
    }

    @Test
    fun aSignedOutAccountSaysWhyAndOffersSignInAndRemove() {
        var added = 0
        val removed = mutableListOf<String?>()
        settings(
            accounts = listOf(GitHubAccountView("alice", true), GitHubAccountView("bob", false, problem = "GitHub no longer accepts this sign-in. Sign in again.")),
            onAddAccount = { added++ },
            onRemoveAccount = { removed += it },
        )
        rule.onNodeWithTag("account_status_bob").assertTextContains("no longer accepts", substring = true)
        rule.onNodeWithTag("sign_out_bob").assertDoesNotExist()
        rule.onNodeWithTag("sign_in_bob").performClick()
        assertEquals(1, added)
        rule.onNodeWithTag("remove_bob").performClick()
        rule.onNodeWithTag("remove_account_confirm").performClick()
        assertEquals(listOf<String?>("bob"), removed)
    }

    @Test
    fun theHostSheetNamesEachHostsAccountAndListsASignedOutAccountsHostsApart() {
        val catalog = HostCatalog(
            list = HostList.Loaded(listOf(HostEntry(desk, isLastUsed = false, account = "alice"))),
            accounts = listOf(GitHubAccountView("alice", true), GitHubAccountView("bob", false, problem = "Signed out.")),
            signedOutHosts = listOf(HostEntry(work, isLastUsed = false, account = "bob")),
        )
        var switched = 0
        rule.setContent { AhpTheme { HostSheet(catalog, null, null, {}, {}, { switched++ }, {}, {}) } }
        // With only one account signed in, hosts carry no account label; the signed-out one's hosts are listed, not tappable.
        rule.onNodeWithTag("host_t-desk").assertIsDisplayed()
        rule.onNodeWithTag("signed_out_host_t-work").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("signed_out_host_t-work").assertTextContains("bob is signed out", substring = true)
        rule.onNodeWithTag("account_problem_bob").assertIsDisplayed()
        rule.onNodeWithTag("signed_out_host_t-work").performClick()
        assertEquals(0, switched)
    }

    @Test
    fun withTwoAccountsSignedInEachHostSaysWhoseItIs() {
        val catalog = HostCatalog(
            list = HostList.Loaded(listOf(HostEntry(desk, isLastUsed = false, account = "alice"), HostEntry(work, isLastUsed = false, account = "bob"))),
            accounts = listOf(GitHubAccountView("alice", true), GitHubAccountView("bob", true)),
        )
        rule.setContent { AhpTheme { HostSheet(catalog, null, null, {}, {}, {}, {}, {}) } }
        rule.onNodeWithTag("host_t-desk").assertTextContains("alice", substring = true)
        rule.onNodeWithTag("host_t-work").assertTextContains("bob", substring = true)
    }
}
