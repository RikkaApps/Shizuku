package moe.shizuku.manager.management

import android.view.LayoutInflater
import android.view.ViewGroup
import moe.shizuku.manager.databinding.AppListUnverifiedBinding
import rikka.recyclerview.BaseViewHolder
import rikka.recyclerview.BaseViewHolder.Creator

class UnverifiedViewHolder(binding: AppListUnverifiedBinding) : BaseViewHolder<AppsAdapter.Unverified>(binding.root) {

    companion object {
        @JvmField
        val CREATOR = Creator<AppsAdapter.Unverified> { inflater: LayoutInflater, parent: ViewGroup? ->
            UnverifiedViewHolder(AppListUnverifiedBinding.inflate(inflater, parent, false))
        }
    }
}
