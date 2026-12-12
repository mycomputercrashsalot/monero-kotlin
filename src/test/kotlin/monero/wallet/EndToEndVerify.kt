package monero.wallet

import monero.common.MoneroRpcConnection
import monero.daemon.MoneroDaemonRpc
import monero.daemon.model.MoneroNetworkType
import monero.wallet.model.MoneroTxConfig
import monero.wallet.model.MoneroTxWallet
import monero.wallet.model.MoneroWalletConfig
import monero.RegtestSupport
import monero.LwsSupport
import org.junit.jupiter.api.Test
import java.math.BigInteger
import monero.wallet.model.MoneroWalletListener

/**
 * The end to end flow of a light wallet on the native rig: the creation, the funding, the direct send, the
 * view only companion that builds an unsigned set, and the full wallet that signs and relays it. One test,
 * the whole story, against the daemon and the lws that the environment names.
 */
@org.junit.jupiter.api.Tag("integration")
@org.junit.jupiter.api.Tag("light")
class EndToEndVerify {

    @Test
    fun theWalletWorksAsWanted() {
        val daemon = MoneroDaemonRpc(MoneroRpcConnection("http://127.0.0.1:18081"))
        val connection = MoneroRpcConnection("http://127.0.0.1:8443")

        // the wallet: a fresh account on the server
        val config = MoneroWalletConfig()
        config.networkType = MoneroNetworkType.MAINNET
        val wallet = MoneroWalletLight.createWallet(config, connection)

        // the funding: coinbases to the wallet and to an address no server watches, which the
        // ring of the send needs for its decoys
        var rounds = 0
        var funded = false
        while (!funded && rounds++ < 10) {
            RegtestSupport.mineBlocks(2, wallet.getPrimaryAddress())
            val decoy = MoneroWalletKeys.createWalletRandom(config).use { it.getPrimaryAddress() }
            RegtestSupport.mineBlocks(63, decoy)
            LwsSupport.waitScannedToChain(wallet.getPrimaryAddress(), wallet.getPrivateViewKey(), java.time.Duration.ofMinutes(5))
            wallet.sync()
            funded = wallet.getUnlockedBalance().signum() > 0
        }
        check(funded) { "the wallet never kept unlocked money" }
        val seed = wallet.getSeed()

        // the direct send: a relay the wallet does itself
        val to = MoneroWalletKeys.createWalletRandom(config).use { it.getPrimaryAddress() }
        val spender = MoneroWalletLight.openWallet(config.also { it.seed = seed }, connection)
        spender.sync()
        val sentConfig = MoneroTxConfig()
        sentConfig.accountIndex = 0
        sentConfig.addDestination(to, BigInteger.valueOf(5).multiply(BigInteger.TEN.pow(12)))
        sentConfig.relay = true
        val sent = spender.createTxs(sentConfig).single()
        check(sent.isRelayed == true) { "the direct send never relayed" }

        // the chain holds the direct send and ages its change, which funds the companion's build:
        // a build on the state before the send names the coinbase that the send already spent
        RegtestSupport.mineBlocks(12, to)
        LwsSupport.waitScannedToChain(spender.getPrimaryAddress(), spender.getPrivateViewKey(), java.time.Duration.ofMinutes(5))

        // the view only companion: it builds, the full wallet signs and relays
        val viewOnlyConfig = MoneroWalletConfig()
        viewOnlyConfig.networkType = MoneroNetworkType.MAINNET
        viewOnlyConfig.primaryAddress = spender.getPrimaryAddress()
        viewOnlyConfig.privateViewKey = spender.getPrivateViewKey()
        val viewOnly = MoneroWalletLight.openWallet(viewOnlyConfig, connection)
        viewOnly.sync()
        val unsignedConfig = MoneroTxConfig()
        unsignedConfig.accountIndex = 0
        unsignedConfig.addDestination(to, BigInteger.valueOf(2).multiply(BigInteger.TEN.pow(12)))
        unsignedConfig.relay = false
        val unsignedHex = viewOnly.createTxs(unsignedConfig).single().txSet?.unsignedTxHex!!
        val described = spender.describeUnsignedTxSet(unsignedHex)
        val signed = spender.signTxs(described).single()
        val hash = spender.submitTxs(signed.txSet?.signedTxHex!!).single()
        check(hash.isNotEmpty()) { "the relay answered no hash" }

        // the listener hears the wallet work
        var heard = 0
        wallet.addListener(object : MoneroWalletListener() {
            override fun onNewBlock(height: Long) { heard++ }
        })
        wallet.sync()
        check(heard > 0) { "the listener heard the wallet" }
    }
}
