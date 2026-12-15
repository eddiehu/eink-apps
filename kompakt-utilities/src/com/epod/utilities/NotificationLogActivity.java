package com.epod.utilities;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.TimeZone;

/**
 * Stage 2 paged E-Ink notification log screen showing All, Pings, and Active notifications.
 */
public class NotificationLogActivity extends Activity {
    private static final int TAB_ALL = 0;
    private static final int TAB_PINGS = 1;
    private static final int TAB_ACTIVE = 2;
    private static final int PAGE_SIZE = 3;

    private TextView permAccessBtn;
    private TextView adbHintView;
    private TextView loggingToggleBtn;
    private TextView clearBtn;

    private TextView tabAllBtn;
    private TextView tabPingsBtn;
    private TextView tabActiveBtn;

    private LinearLayout listContainer;
    private LinearLayout pagingFooter;
    private TextView prevPageBtn;
    private TextView pageInfoView;
    private TextView nextPageBtn;

    private int currentTab = TAB_ALL;
    private int currentPage = 0;
    private String expandedKey = null;
    private boolean clearArmed = false;

    private final Runnable notifListener = () -> {
        clearArmed = false;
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
        render();
    }

    @Override
    protected void onPause() {
        UtilitiesNotificationListener.removeListener(notifListener);
        clearArmed = false;
        super.onPause();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.setFillViewport(true);

        int pad = UiKit.dp(this, 14);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(pad, UiKit.dp(this, 12), pad, UiKit.dp(this, 14));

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
                currentPage = 0;
                UtilitiesNotificationListener.clearLog(this);
                render();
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

        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(listContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Paging footer
        pagingFooter = new LinearLayout(this);
        pagingFooter.setOrientation(LinearLayout.HORIZONTAL);
        pagingFooter.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footerLp.topMargin = UiKit.dp(this, 4);

        prevPageBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 6);
        prevPageBtn.setText("< Prev");
        prevPageBtn.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 6), UiKit.dp(this, 8), UiKit.dp(this, 6));
        prevPageBtn.setOnClickListener(v -> {
            if (currentPage > 0) {
                currentPage--;
                clearArmed = false;
                render();
            }
        });
        pagingFooter.addView(prevPageBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        pageInfoView = UiKit.makeText(this, UiKit.FONT_CAPTION, true);
        pageInfoView.setGravity(Gravity.CENTER);
        pageInfoView.setFontFeatureSettings("tnum");
        pagingFooter.addView(pageInfoView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        nextPageBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 6);
        nextPageBtn.setText("Next >");
        nextPageBtn.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 6), UiKit.dp(this, 8), UiKit.dp(this, 6));
        nextPageBtn.setOnClickListener(v -> {
            currentPage++;
            clearArmed = false;
            render();
        });
        pagingFooter.addView(nextPageBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(pagingFooter, footerLp);

        scroll.addView(root);
        return scroll;
    }

    private TextView makeTabButton(int tabId, int rightMarginDp) {
        TextView btn = UiKit.makeButton(this, UiKit.FONT_CAPTION, 7);
        btn.setPadding(UiKit.dp(this, 4), UiKit.dp(this, 7), UiKit.dp(this, 4), UiKit.dp(this, 7));
        UiKit.enableAutoSize(btn, UiKit.FONT_BADGE, UiKit.FONT_CAPTION);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setOnClickListener(v -> {
            if (currentTab != tabId) {
                currentTab = tabId;
                currentPage = 0;
                expandedKey = null;
            }
            clearArmed = false;
            render();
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
        List<NotificationLogStore.Entry> activeEntries = UtilitiesNotificationListener.getActiveSnapshot(this);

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

        listContainer.removeAllViews();

        if (activeList.isEmpty()) {
            pagingFooter.setVisibility(View.GONE);
            listContainer.addView(buildEmptyCard(granted));
            return;
        }

        int totalPages = (activeList.size() + PAGE_SIZE - 1) / PAGE_SIZE;
        if (currentPage >= totalPages) {
            currentPage = totalPages - 1;
        }
        if (currentPage < 0) {
            currentPage = 0;
        }

        int start = currentPage * PAGE_SIZE;
        int end = Math.min(activeList.size(), start + PAGE_SIZE);
        long nowMs = System.currentTimeMillis();
        TimeZone tz = TimeZone.getDefault();

        for (int i = start; i < end; i++) {
            NotificationLogStore.Entry entry = activeList.get(i);
            listContainer.addView(buildEntryCard(entry, nowMs, tz));
        }

        if (totalPages > 1) {
            pagingFooter.setVisibility(View.VISIBLE);
            prevPageBtn.setVisibility(currentPage > 0 ? View.VISIBLE : View.INVISIBLE);
            nextPageBtn.setVisibility(currentPage < totalPages - 1 ? View.VISIBLE : View.INVISIBLE);
            pageInfoView.setText("Page " + (currentPage + 1) + " / " + totalPages);
        } else {
            pagingFooter.setVisibility(View.GONE);
        }
    }

    private View buildEmptyCard(boolean granted) {
        TextView empty = UiKit.makeText(this, UiKit.FONT_BODY, false);
        empty.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 14), UiKit.dp(this, 12), UiKit.dp(this, 14));
        empty.setBackground(UiKit.makeBorderBox(this, 6));
        if (!granted) {
            empty.setText("Notification access is not granted yet. Tap \"Grant Notification Access\" above to start logging.");
        } else if (currentTab == TAB_ACTIVE) {
            empty.setText(UtilitiesNotificationListener.isConnected()
                    ? "No active notifications right now."
                    : "Notification listener is connecting…");
        } else if (currentTab == TAB_PINGS) {
            empty.setText("No alerting notifications logged yet.");
        } else {
            empty.setText("No notifications logged yet.");
        }
        return empty;
    }

    private View buildEntryCard(NotificationLogStore.Entry entry, long nowMs, TimeZone tz) {
        String id = entryIdentity(entry);
        boolean expanded = id.equals(expandedKey);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.makeBorderBox(this, 6));
        card.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 8));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = UiKit.dp(this, 6);
        card.setLayoutParams(cardLp);

        card.setOnClickListener(v -> {
            expandedKey = expanded ? null : id;
            clearArmed = false;
            render();
        });

        // Header line: App Label + tag + timestamp
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView appView = UiKit.makeText(this, UiKit.FONT_BODY, true);
        appView.setText(!entry.appLabel.isEmpty() ? entry.appLabel : entry.packageName);
        appView.setSingleLine(true);
        appView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams appLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        appLp.rightMargin = UiKit.dp(this, 4);
        header.addView(appView, appLp);

        String tagLabel = buildTagLabel(entry);
        if (!tagLabel.isEmpty()) {
            TextView tagView = makeTagPill(tagLabel, entry.audibleConfirmed);
            LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tagLp.rightMargin = UiKit.dp(this, 6);
            header.addView(tagView, tagLp);
        }

        TextView timeView = UiKit.makeText(this, UiKit.FONT_CAPTION, false);
        timeView.setText(NotificationLogStore.formatTimestamp(entry.timestampMs, nowMs, tz));
        timeView.setFontFeatureSettings("tnum");
        header.addView(timeView);

        card.addView(header);

        if (!entry.title.isEmpty()) {
            TextView titleView = UiKit.makeText(this, UiKit.FONT_BODY, true);
            titleView.setText(entry.title);
            if (!expanded) {
                titleView.setSingleLine(true);
                titleView.setEllipsize(TextUtils.TruncateAt.END);
            }
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tLp.topMargin = UiKit.dp(this, 2);
            card.addView(titleView, tLp);
        }

        if (!entry.text.isEmpty()) {
            TextView textView = UiKit.makeText(this, UiKit.FONT_BODY, false);
            textView.setText(entry.text);
            if (!expanded) {
                textView.setMaxLines(2);
                textView.setEllipsize(TextUtils.TruncateAt.END);
            }
            LinearLayout.LayoutParams txLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            txLp.topMargin = UiKit.dp(this, 1);
            card.addView(textView, txLp);
        }

        if (expanded) {
            View divider = new View(this);
            divider.setBackgroundColor(Color.BLACK);
            LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 1));
            divLp.topMargin = UiKit.dp(this, 6);
            divLp.bottomMargin = UiKit.dp(this, 6);
            card.addView(divider, divLp);

            addMetaLine(card, "Package: " + (entry.packageName.isEmpty() ? "?" : entry.packageName));
            addMetaLine(card, "Channel: " + formatChannel(entry));
            addMetaLine(card, "Importance: "
                    + NotificationLogStore.formatImportance(entry.importance)
                    + " • " + formatAlertStatus(entry));

            if (!entry.packageName.isEmpty()) {
                TextView appSettingsBtn = UiKit.makeButton(this, UiKit.FONT_BUTTON, 6);
                appSettingsBtn.setText("App Notification Settings");
                appSettingsBtn.setOnClickListener(v ->
                        UiKit.openAppNotificationSettings(this, entry.packageName));
                LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                btnLp.topMargin = UiKit.dp(this, 6);
                card.addView(appSettingsBtn, btnLp);
            }
        }

        return card;
    }

    private void addMetaLine(LinearLayout parent, String text) {
        TextView tv = UiKit.makeText(this, UiKit.FONT_CAPTION, false);
        tv.setText(text);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = UiKit.dp(this, 2);
        parent.addView(tv, lp);
    }

    private TextView makeTagPill(String label, boolean inverted) {
        TextView tv = UiKit.makeText(this, UiKit.FONT_BADGE, true);
        tv.setText(label);
        tv.setFontFeatureSettings("tnum");
        tv.setPadding(UiKit.dp(this, 5), UiKit.dp(this, 1), UiKit.dp(this, 5), UiKit.dp(this, 1));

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
        return tv;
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
}
