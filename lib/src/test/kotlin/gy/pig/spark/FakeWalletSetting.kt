package gy.pig.spark

import spark.Spark

/**
 * The coordinator's wallet setting, as `update_wallet_setting` and `query_wallet_setting` keep
 * it.
 */
internal class FakeWalletSetting {
    var setting: Spark.WalletSetting = Spark.WalletSetting.getDefaultInstance()
        @Synchronized get

        @Synchronized set

    private val updatesList = mutableListOf<Spark.UpdateWalletSettingRequest>()

    /** Every `update_wallet_setting` request, in order. */
    val updates: List<Spark.UpdateWalletSettingRequest> @Synchronized get() = updatesList.toList()

    /**
     * Whether updates leave the viewer key as it is, as an operator that does not know the field
     * skips it.
     */
    var ignoresViewerKey: Boolean = false
        @Synchronized get

        @Synchronized set

    @Synchronized
    fun update(request: Spark.UpdateWalletSettingRequest): Spark.WalletSetting {
        updatesList.add(request)
        val next = setting.toBuilder()
        if (request.hasPrivateEnabled()) next.privateEnabled = request.privateEnabled
        if (!ignoresViewerKey) {
            when (request.masterIdentityPublicKeyCase) {
                Spark.UpdateWalletSettingRequest.MasterIdentityPublicKeyCase.SET_MASTER_IDENTITY_PUBLIC_KEY ->
                    next.masterIdentityPublicKey = request.setMasterIdentityPublicKey
                Spark.UpdateWalletSettingRequest.MasterIdentityPublicKeyCase.CLEAR_MASTER_IDENTITY_PUBLIC_KEY ->
                    if (request.clearMasterIdentityPublicKey) next.clearMasterIdentityPublicKey()
                else -> Unit
            }
        }
        setting = next.build()
        return setting
    }
}
