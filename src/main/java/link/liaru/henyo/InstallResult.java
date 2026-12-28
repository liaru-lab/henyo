package link.liaru.henyo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class InstallResult extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        Delivery.onResult(context, intent);
    }
}
