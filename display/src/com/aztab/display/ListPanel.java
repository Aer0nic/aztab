package com.aztab.display;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** Overlay list (Up next, results) shown over the video area. */
final class ListPanel extends LinearLayout {
    static final class Item {
        final String id, title, subtitle; final int flags; final Bitmap icon;
        Item(String id, String title, String subtitle, int flags, Bitmap icon) {
            this.id = id; this.title = title; this.subtitle = subtitle; this.flags = flags; this.icon = icon;
        }
    }

    interface Listener { void onItem(Item item); void onClose(); }

    private final TextView title;
    private final List<Item> items = new ArrayList<>();
    private final BaseAdapter adapter;
    private final float d;

    ListPanel(Context c, Listener l) {
        super(c);
        d = c.getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        setBackgroundColor(0xF00E0F12);
        setClickable(true);

        LinearLayout header = new LinearLayout(c);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(8), dp(8), dp(8));
        title = new TextView(c);
        title.setTextColor(0xFFF2F2F4);
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LayoutParams(0, -2, 1));
        TextView close = new TextView(c);
        close.setText("✕");
        close.setTextSize(24);
        close.setTextColor(0xFFF2F2F4);
        close.setPadding(dp(16), dp(4), dp(16), dp(4));
        close.setOnClickListener(v -> l.onClose());
        header.addView(close);
        addView(header, new LayoutParams(-1, -2));

        ListView list = new ListView(c);
        list.setDivider(null);
        adapter = new BaseAdapter() {
            @Override public int getCount() { return items.size(); }
            @Override public Object getItem(int i) { return items.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View v, ViewGroup parent) {
                Row row = v instanceof Row ? (Row) v : new Row(c);
                row.bind(items.get(i));
                return row;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, i, id) -> l.onItem(items.get(i)));
        addView(list, new LayoutParams(-1, 0, 1));
    }

    private int dp(int v) { return Math.round(v * d); }

    void show(String t, List<Item> list) {
        title.setText(t);
        items.clear();
        items.addAll(list);
        adapter.notifyDataSetChanged();
        setVisibility(VISIBLE);
    }

    private final class Row extends LinearLayout {
        final ImageView icon;
        final TextView t1, t2;

        Row(Context c) {
            super(c);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(16), dp(8), dp(16), dp(8));
            icon = new ImageView(c);
            icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
            addView(icon, new LayoutParams(dp(48), dp(48)));
            LinearLayout col = new LinearLayout(c);
            col.setOrientation(VERTICAL);
            col.setPadding(dp(14), 0, 0, 0);
            t1 = new TextView(c);
            t1.setTextColor(0xFFF2F2F4);
            t1.setTextSize(17);
            t1.setSingleLine();
            t1.setEllipsize(TextUtils.TruncateAt.END);
            t2 = new TextView(c);
            t2.setTextColor(0xFF9A9DA4);
            t2.setTextSize(14);
            t2.setSingleLine();
            t2.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(t1);
            col.addView(t2);
            addView(col, new LayoutParams(0, -2, 1));
        }

        void bind(Item it) {
            icon.setImageBitmap(it.icon);
            icon.setBackgroundColor(it.icon == null ? 0xFF2A2C31 : 0);
            t1.setText(it.title);
            t2.setText(it.subtitle);
            t2.setVisibility(it.subtitle.isEmpty() ? GONE : VISIBLE);
        }
    }
}
