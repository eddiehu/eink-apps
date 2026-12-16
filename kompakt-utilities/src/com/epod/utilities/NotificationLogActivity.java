package com.epod.utilities;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.Collections;
import java.util.List;
import java.util.TimeZone;

/**
 * Stage 2 scrollable E-Ink notification log screen showing All, Pings, and Active notifications.
 */
public class NotificationLogActivity extends Activity {
    private static final int TAB_ALL = 0;
    private static final int TAB_PINGS = 1;
    private static final int TAB_ACTIVE = 2;

    private TextView permAccessBtn;
    private TextView adbHintView;
    private TextView loggingToggleBtn;
    private TextView clearBtn;

    private TextView tabAllBtn;
    private TextView tabPingsBtn;
    private TextView tabActiveBtn;

    private TextView emptyView;
    private ListView listView;
    private EntryAdapter adapter;

    private int currentTab = TAB_ALL;
    private String expandedKey = null;
    private boolean clearArmed = false;
    private List<NotificationLogStore.Entry> cachedActiveEntries = Collections.emptyList();
    private int activeSnapshotGen = 0;

    private final Runnable notifListener = () -> {
        clearArmed = false;
        refreshActiveSnapshotAsync();
        render();
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
    }

    @Override
    protected void onResume() {
        super.onResume();
        UtilitiesNotificationListener.addListener(notifListener);
        clearArmed = false;
        refreshActiveSnapshotAsync();
        render();
    }

    @Override
    protected void onPause() {
        UtilitiesNotificationListener.removeListener(notifListener);
        activeSnapshotGen++;
        clearArmed = false;
        super.onPause();
    }

    private void refreshActiveSnapshotAsync() {
        final int gen = ++activeSnapshotGen;
        UtilitiesNotificationListener.loadActiveSnapshotAsync(this, snapshot -> {
            if (gen != activeSnapshotGen || isFinishing() || isDestroyed()) {
                return;
            }
            cachedActiveEntries = snapshot != null ? snapshot : Collections.emptyList();
            render();
        });
    }

    private View buildUi() {
        int pad = UiKit.dp(this, 14);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.setPadding(pad, UiKit.dp(this, 12), pad, 0);

        LinearLayout topBar = UiKit.makeTopBar(this, "Notifications");
        LinearLayout.LayoutParams topLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topLp.bottomMargin = UiKit.dp(this, 10);
        root.addView(topBar, topLp);

        permAccessBtn = UiKit.makeNotificationAccessButton(this);
        root.addView(permAccessBtn, UiKit.btnParams(this, 6));

        adbHintView = UiKit.makeText(this, UiKit.FONT_CAPTION, false);
        adbHintView.setText("ADB: adb shell cmd notification allow_listener com.epod.utilities/.UtilitiesNotificationListener");
        adbHintView.setPadding(0, 0, 0, UiKit.dp(this, 8));
        root.addView(adbHintView);

        // Control row: Logging ON/OFF + Clear (2-tap confirm)
        LinearLayout controlRow = new LinearLayout(this);
        controlRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams ctrlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ctrlLp.bottomMargin = UiKit.dp(this, 8);

        int ctrlPadX = UiKit.dp(this, 6);
        int ctrlPadY = UiKit.dp(this, 7);
        loggingToggleBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 7);
        loggingToggleBtn.setPadding(ctrlPadX, ctrlPadY, ctrlPadX, ctrlPadY);
        UiKit.enableAutoSize(loggingToggleBtn, UiKit.FONT_BADGE, UiKit.FONT_BUTTON);
        loggingToggleBtn.setEllipsize(TextUtils.TruncateAt.END);
        loggingToggleBtn.setOnClickListener(v -> {
            boolean next = !Prefs.isNotificationLogEnabled(this);
            Prefs.setNotificationLogEnabled(this, next);
            if (next) {
                UtilitiesNotificationListener.syncActiveIntoLog(this);
            }
            clearArmed = false;
            render();
        });
        LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f);
        toggleLp.rightMargin = UiKit.dp(this, 8);
        controlRow.addView(loggingToggleBtn, toggleLp);

        clearBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 7);
        clearBtn.setPadding(ctrlPadX, ctrlPadY, ctrlPadX, ctrlPadY);
        UiKit.enableAutoSize(clearBtn, UiKit.FONT_BADGE, UiKit.FONT_BUTTON);
        clearBtn.setEllipsize(TextUtils.TruncateAt.END);
        clearBtn.setOnClickListener(v -> {
            if (!clearArmed) {
                clearArmed = true;
                render();
            } else {
                clearArmed = false;
                expandedKey = null;
                UtilitiesNotificationListener.clearLog(this);
                render();
                listView.setSelection(0);
            }
        });
        controlRow.addView(clearBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(controlRow, ctrlLp);

        // 3-tab filter bar: All (N) | Pings (M) | Active (K)
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tabRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabRowLp.bottomMargin = UiKit.dp(this, 8);

        int tabGap = UiKit.dp(this, 6);
        tabAllBtn = makeTabButton(TAB_ALL, tabGap);
        tabPingsBtn = makeTabButton(TAB_PINGS, tabGap);
        tabActiveBtn = makeTabButton(TAB_ACTIVE, 0);
        tabRow.addView(tabAllBtn);
        tabRow.addView(tabPingsBtn);
        tabRow.addView(tabActiveBtn);
        root.addView(tabRow, tabRowLp);

        emptyView = UiKit.makeText(this, UiKit.FONT_BODY, false);
        emptyView.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 14), UiKit.dp(this, 12), UiKit.dp(this, 14));
        emptyView.setBackground(UiKit.makeBorderBox(this, 6));
        LinearLayout.LayoutParams emptyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        emptyLp.bottomMargin = UiKit.dp(this, 14);
        emptyView.setVisibility(View.GONE);
        root.addView(emptyView, emptyLp);

        adapter = new EntryAdapter();
        listView = new ListView(this);
        listView.setAdapter(adapter);
        listView.setBackgroundColor(Color.WHITE);
        listView.setCacheColorHint(Color.WHITE);
        listView.setDivider(new ColorDrawable(Color.TRANSPARENT));
        listView.setDividerHeight(UiKit.dp(this, 6));
        listView.setSelector(new ColorDrawable(Color.TRANSPARENT));
        listView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        listView.setVerticalScrollBarEnabled(false);
        listView.setItemsCanFocus(true);
        listView.setClipToPadding(false);
        listView.setPadding(0, 0, 0, UiKit.dp(this, 14));
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return root;
    }

    private TextView makeTabButton(int tabId, int rightMarginDp) {
        TextView btn = UiKit.makeButton(this, UiKit.FONT_CAPTION, 7);
        btn.setPadding(UiKit.dp(this, 4), UiKit.dp(this, 7), UiKit.dp(this, 4), UiKit.dp(this, 7));
        UiKit.enableAutoSize(btn, UiKit.FONT_BADGE, UiKit.FONT_CAPTION);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setOnClickListener(v -> {
            boolean tabChanged = currentTab != tabId;
            if (tabChanged) {
                currentTab = tabId;
                expandedKey = null;
            }
            clearArmed = false;
            if (tabId == TAB_ACTIVE) {
                refreshActiveSnapshotAsync();
            }
            render();
            if (tabChanged) {
                listView.setSelection(0);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = rightMarginDp;
        btn.setLayoutParams(lp);
        return btn;
    }

    private void render() {
        boolean granted = UtilitiesNotificationListener.isAccessGranted(this);
        permAccessBtn.setVisibility(granted ? View.GONE : View.VISIBLE);
        adbHintView.setVisibility(granted ? View.GONE : View.VISIBLE);

        boolean loggingOn = Prefs.isNotificationLogEnabled(this);
        UiKit.styleToggle(loggingToggleBtn, loggingOn, "Logging: ON", "Logging: OFF");
        UiKit.styleToggle(clearBtn, clearArmed, "Confirm Clear", "Clear");

        NotificationLogStore store = UtilitiesNotificationListener.getStore(this);
        List<NotificationLogStore.Entry> allEntries = store.getEntries(false);
        List<NotificationLogStore.Entry> pingEntries = store.getEntries(true);
        List<NotificationLogStore.Entry> activeEntries = cachedActiveEntries;

        UiKit.styleToggle(tabAllBtn, currentTab == TAB_ALL,
                "All (" + allEntries.size() + ")", "All (" + allEntries.size() + ")");
        UiKit.styleToggle(tabPingsBtn, currentTab == TAB_PINGS,
                "Pings (" + pingEntries.size() + ")", "Pings (" + pingEntries.size() + ")");
        UiKit.styleToggle(tabActiveBtn, currentTab == TAB_ACTIVE,
                "Active (" + activeEntries.size() + ")", "Active (" + activeEntries.size() + ")");

        List<NotificationLogStore.Entry> activeList;
        if (currentTab == TAB_PINGS) {
            activeList = pingEntries;
        } else if (currentTab == TAB_ACTIVE) {
            activeList = activeEntries;
        } else {
            activeList = allEntries;
        }

        if (activeList.isEmpty()) {
            adapter.update(Collections.emptyList(), 0L, TimeZone.getDefault());
            listView.setVisibility(View.GONE);
            emptyView.setText(buildEmptyText(granted));
            emptyView.setVisibility(View.VISIBLE);
            return;
        }

        emptyView.setVisibility(View.GONE);
        listView.setVisibility(View.VISIBLE);
        adapter.update(activeList, System.currentTimeMillis(), TimeZone.getDefault());
    }

    private String buildEmptyText(boolean granted) {
        if (!granted) {
            return "Notification access is not granted yet. Tap \"Grant Notification Access\" above to start logging.";
        }
        if (currentTab == TAB_ACTIVE) {
            return UtilitiesNotificationListener.isConnected()
                    ? "No active notifications right now."
                    : "Notification listener is connecting…";
        }
        if (currentTab == TAB_PINGS) {
            return "No alerting notifications logged yet.";
        }
        return "No notifications logged yet.";
    }

    private static final class EntryViewHolder {
        final LinearLayout card;
        final TextView appView;
        final TextView tagView;
        final TextView timeView;
        final TextView titleView;
        final TextView textView;
        final LinearLayout expandedContainer;
        final TextView packageLine;
        final TextView channelLine;
        final TextView importanceLine;
        final TextView appSettingsBtn;

        EntryViewHolder(
                LinearLayout card,
                TextView appView,
                TextView tagView,
                TextView timeView,
                TextView titleView,
                TextView textView,
                LinearLayout expandedContainer,
                TextView packageLine,
                TextView channelLine,
                TextView importanceLine,
                TextView appSettingsBtn) {
            this.card = card;
            this.appView = appView;
            this.tagView = tagView;
            this.timeView = timeView;
            this.titleView = titleView;
            this.textView = textView;
            this.expandedContainer = expandedContainer;
            this.packageLine = packageLine;
            this.channelLine = channelLine;
            this.importanceLine = importanceLine;
            this.appSettingsBtn = appSettingsBtn;
        }
    }

    private EntryViewHolder createEntryViewHolder() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.makeBorderBox(this, 6));
        card.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 8));
        card.setLayoutParams(new AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Header line: App Label + timestamp (full width even at 140% font scale)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView appView = UiKit.makeText(this, UiKit.FONT_BODY, true);
        appView.setSingleLine(true);
        appView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams appLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        appLp.rightMargin = UiKit.dp(this, 6);
        header.addView(appView, appLp);

        TextView timeView = UiKit.makeText(this, UiKit.FONT_CAPTION, false);
        timeView.setSingleLine(true);
        timeView.setFontFeatureSettings("tnum");
        header.addView(timeView);

        card.addView(header);

        // Compact second metadata row for [PING]/[ALERT]/[ONGOING]/repeat badge
        TextView tagView = UiKit.makeText(this, UiKit.FONT_BADGE, true);
        tagView.setFontFeatureSettings("tnum");
        tagView.setPadding(UiKit.dp(this, 5), UiKit.dp(this, 1), UiKit.dp(this, 5), UiKit.dp(this, 1));
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tagLp.topMargin = UiKit.dp(this, 3);
        card.addView(tagView, tagLp);

        TextView titleView = UiKit.makeText(this, UiKit.FONT_BODY, true);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tLp.topMargin = UiKit.dp(this, 2);
        card.addView(titleView, tLp);

        TextView textView = UiKit.makeText(this, UiKit.FONT_BODY, false);
        LinearLayout.LayoutParams txLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        txLp.topMargin = UiKit.dp(this, 1);
        card.addView(textView, txLp);

        LinearLayout expandedContainer = new LinearLayout(this);
        expandedContainer.setOrientation(LinearLayout.VERTICAL);

        View divider = new View(this);
        divider.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 1));
        divLp.topMargin = UiKit.dp(this, 6);
        divLp.bottomMargin = UiKit.dp(this, 6);
        expandedContainer.addView(divider, divLp);

        TextView packageLine = makeMetaLineView();
        expandedContainer.addView(packageLine);
        TextView channelLine = makeMetaLineView();
        expandedContainer.addView(channelLine);
        TextView importanceLine = makeMetaLineView();
        expandedContainer.addView(importanceLine);

        TextView appSettingsBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 6);
        appSettingsBtn.setText("App Notification Settings");
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = UiKit.dp(this, 6);
        expandedContainer.addView(appSettingsBtn, btnLp);

        card.addView(expandedContainer);

        EntryViewHolder holder = new EntryViewHolder(
                card, appView, tagView, timeView, titleView, textView,
                expandedContainer, packageLine, channelLine, importanceLine, appSettingsBtn);
        card.setTag(holder);
        return holder;
    }

    private void bindEntryViewHolder(EntryViewHolder holder, NotificationLogStore.Entry entry, long nowMs, TimeZone tz) {
        String id = entryIdentity(entry);
        boolean expanded = id.equals(expandedKey);

        holder.card.setOnClickListener(v -> {
            expandedKey = expanded ? null : id;
            if (clearArmed) {
                clearArmed = false;
                UiKit.styleToggle(clearBtn, false, "Confirm Clear", "Clear");
            }
            adapter.notifyDataSetChanged();
        });

        holder.appView.setText(!entry.appLabel.isEmpty() ? entry.appLabel : entry.packageName);

        String tagLabel = buildTagLabel(entry);
        if (tagLabel.isEmpty()) {
            holder.tagView.setVisibility(View.GONE);
        } else {
            holder.tagView.setVisibility(View.VISIBLE);
            styleTagPill(holder.tagView, tagLabel, entry.audibleConfirmed);
        }

        holder.timeView.setText(NotificationLogStore.formatTimestamp(entry.timestampMs, nowMs, tz));

        if (entry.title.isEmpty()) {
            holder.titleView.setVisibility(View.GONE);
        } else {
            holder.titleView.setVisibility(View.VISIBLE);
            holder.titleView.setText(entry.title);
            if (!expanded) {
                holder.titleView.setSingleLine(true);
                holder.titleView.setEllipsize(TextUtils.TruncateAt.END);
            } else {
                holder.titleView.setSingleLine(false);
                holder.titleView.setMaxLines(Integer.MAX_VALUE);
                holder.titleView.setEllipsize(null);
            }
        }

        if (entry.text.isEmpty()) {
            holder.textView.setVisibility(View.GONE);
        } else {
            holder.textView.setVisibility(View.VISIBLE);
            holder.textView.setText(entry.text);
            if (!expanded) {
                holder.textView.setMaxLines(2);
                holder.textView.setEllipsize(TextUtils.TruncateAt.END);
            } else {
                holder.textView.setMaxLines(Integer.MAX_VALUE);
                holder.textView.setEllipsize(null);
            }
        }

        if (expanded) {
            holder.expandedContainer.setVisibility(View.VISIBLE);
            holder.packageLine.setText("Package: " + (entry.packageName.isEmpty() ? "?" : entry.packageName));
            holder.channelLine.setText("Channel: " + formatChannel(entry));
            holder.importanceLine.setText("Importance: "
                    + NotificationLogStore.formatImportance(entry.importance)
                    + " • " + formatAlertStatus(entry));
            if (entry.packageName.isEmpty()) {
                holder.appSettingsBtn.setVisibility(View.GONE);
                holder.appSettingsBtn.setOnClickListener(null);
            } else {
                holder.appSettingsBtn.setVisibility(View.VISIBLE);
                holder.appSettingsBtn.setOnClickListener(v ->
                        UiKit.openAppNotificationSettings(this, entry.packageName));
            }
        } else {
            holder.expandedContainer.setVisibility(View.GONE);
        }
    }

    private TextView makeMetaLineView() {
        TextView tv = UiKit.makeText(this, UiKit.FONT_CAPTION, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = UiKit.dp(this, 2);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void styleTagPill(TextView tv, String label, boolean inverted) {
        tv.setText(label);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(UiKit.dp(this, 3));
        if (inverted) {
            bg.setColor(Color.BLACK);
            tv.setTextColor(Color.WHITE);
        } else {
            bg.setColor(Color.WHITE);
            bg.setStroke(UiKit.dp(this, 1), Color.BLACK);
            tv.setTextColor(Color.BLACK);
        }
        tv.setBackground(bg);
    }

    private static String buildTagLabel(NotificationLogStore.Entry entry) {
        String base;
        if (entry.audibleConfirmed) {
            base = "[PING]";
        } else if (entry.alerted) {
            base = "[ALERT]";
        } else if (entry.ongoing) {
            base = "[ONGOING]";
        } else {
            base = "";
        }
        if (entry.repeatCount > 1) {
            String repeat = "×" + entry.repeatCount;
            return base.isEmpty() ? repeat : base + " " + repeat;
        }
        return base;
    }

    private static String formatChannel(NotificationLogStore.Entry entry) {
        if (!entry.channelName.isEmpty() && !entry.channelId.isEmpty()
                && !entry.channelName.equals(entry.channelId)) {
            return entry.channelName + " (" + entry.channelId + ")";
        }
        if (!entry.channelName.isEmpty()) {
            return entry.channelName;
        }
        if (!entry.channelId.isEmpty()) {
            return entry.channelId;
        }
        return "Unknown";
    }

    private static String formatAlertStatus(NotificationLogStore.Entry entry) {
        if (entry.audibleConfirmed) {
            return "Confirmed ping";
        }
        if (entry.alerted) {
            return "Alerting channel";
        }
        return "Silent";
    }

    private String entryIdentity(NotificationLogStore.Entry entry) {
        if (currentTab == TAB_ACTIVE) {
            return !entry.notifKey.isEmpty()
                    ? ("active:" + entry.notifKey)
                    : ("active:" + entry.packageName + "|" + entry.channelId + "|" + entry.title);
        }
        return entry.packageName + "|" + entry.notifKey + "|" + entry.firstTimestampMs;
    }

    private final class EntryAdapter extends BaseAdapter {
        private List<NotificationLogStore.Entry> items = Collections.emptyList();
        private long nowMs = 0L;
        private TimeZone tz = TimeZone.getDefault();

        void update(List<NotificationLogStore.Entry> newItems, long nowMs, TimeZone tz) {
            this.items = newItems;
            this.nowMs = nowMs;
            this.tz = tz;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public NotificationLogStore.Entry getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            EntryViewHolder holder;
            if (convertView != null && convertView.getTag() instanceof EntryViewHolder) {
                holder = (EntryViewHolder) convertView.getTag();
            } else {
                holder = createEntryViewHolder();
            }
            bindEntryViewHolder(holder, items.get(position), nowMs, tz);
            return holder.card;
        }
    }
}
