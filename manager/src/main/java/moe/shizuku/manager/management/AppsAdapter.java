package moe.shizuku.manager.management;

import android.content.pm.PackageInfo;

import java.util.List;

import rikka.recyclerview.BaseRecyclerViewAdapter;
import rikka.recyclerview.ClassCreatorPool;

public class AppsAdapter extends BaseRecyclerViewAdapter<ClassCreatorPool> {

    /** Set by the screen: where the rows read whether an app is allowed, and change it. */
    public AppsViewModel viewModel;

    /** The row above the apps when the server is not known to be the one this app started. */
    public static final class Unverified {
        private static final Unverified INSTANCE = new Unverified();
    }

    private boolean unverified;

    public void setUnverified(boolean unverified) {
        if (this.unverified == unverified) return;
        this.unverified = unverified;
        // Without rows yet, it comes with them.
        if (getItems().isEmpty()) return;
        if (unverified) {
            getItems().add(0, Unverified.INSTANCE);
            notifyItemInserted(0);
        } else {
            getItems().remove(0);
            notifyItemRemoved(0);
        }
    }

    public AppsAdapter() {
        super();

        getCreatorPool().putRule(PackageInfo.class, AppViewHolder.CREATOR);
        getCreatorPool().putRule(Unverified.class, UnverifiedViewHolder.CREATOR);
        getCreatorPool().putRule(Object.class, EmptyViewHolder.CREATOR);
        setHasStableIds(true);
    }

    @Override
    public long getItemId(int position) {
        // The same app gets the same id on each read: a PackageInfo's hash is its identity, new
        // for every list read, which made every row a new one and drew them all again.
        Object item = getItemAt(position);
        if (item instanceof PackageInfo) {
            PackageInfo pi = (PackageInfo) item;
            int uid = pi.applicationInfo != null ? pi.applicationInfo.uid : 0;
            return ((long) uid << 32) | (pi.packageName.hashCode() & 0xffffffffL);
        }
        if (item instanceof Unverified) {
            return -2L;
        }
        // The "no apps" row, the only other one.
        return -1L;
    }

    @Override
    public ClassCreatorPool onCreateCreatorPool() {
        return new ClassCreatorPool();
    }

    public void updateData(List<PackageInfo> data) {
        getItems().clear();
        if (unverified) {
            getItems().add(Unverified.INSTANCE);
        }
        if (data.isEmpty()) {
            getItems().add(new Object());
        } else {
            getItems().addAll(data);
        }
        notifyDataSetChanged();
    }
}
