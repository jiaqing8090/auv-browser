package com.auv.browser;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.Uri;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

final class BookmarkPage {
    private static final int BACKGROUND = 0xfffcfdfb;
    private static final int TEXT = 0xff182a27;
    private static final int SECONDARY = 0xff526660;
    private final MainActivity activity;
    private final Dialog dialog;
    private final ArrayList<BrowserDb.Bookmark> visible = new ArrayList<>();
    private final Set<Long> selected = new HashSet<>();
    private ArrayList<BrowserDb.Bookmark> bookmarks;
    private EditText search;
    private TextView heading;
    private Button action;
    private Button selection;
    private BaseAdapter adapter;
    private boolean selecting;

    BookmarkPage(MainActivity activity) {
        this.activity = activity;
        dialog = new Dialog(activity,android.R.style.Theme_Material_Light_NoActionBar);
    }

    void show() {
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(BACKGROUND);
        panel.setFocusableInTouchMode(true);
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(panel,(view,insets) -> {
            androidx.core.graphics.Insets edges = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()
                    | androidx.core.view.WindowInsetsCompat.Type.displayCutout() | androidx.core.view.WindowInsetsCompat.Type.ime());
            view.setPadding(edges.left,edges.top,edges.right,edges.bottom);
            return insets;
        });
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(activity.control("返回","返回浏览器",dialog::dismiss),new LinearLayout.LayoutParams(dp(64),dp(52)));
        heading = text("书签",20,TEXT);
        header.addView(heading,new LinearLayout.LayoutParams(0,-2,1));
        selection = activity.control("多选","切换多选",() -> setSelecting(!selecting));
        header.addView(selection,new LinearLayout.LayoutParams(dp(70),dp(52)));
        panel.addView(header);

        search = new EditText(activity);
        search.setTextColor(TEXT);
        search.setHintTextColor(SECONDARY);
        search.setHint("搜索标题或网址");
        search.setSingleLine(true);
        search.setTextSize(15);
        search.setPadding(dp(16),0,dp(16),0);
        search.setBackground(activity.rounded(0xffedf3ef,14));
        LinearLayout.LayoutParams searchLayout = new LinearLayout.LayoutParams(-1,dp(46));
        searchLayout.setMargins(dp(16),dp(4),dp(16),dp(12));
        panel.addView(search,searchLayout);

        FrameLayout content = new FrameLayout(activity);
        ListView list = new ListView(activity);
        content.addView(list,new FrameLayout.LayoutParams(-1,-1));
        TextView empty = text("",15,SECONDARY);
        empty.setGravity(Gravity.CENTER);
        content.addView(empty,new FrameLayout.LayoutParams(-1,-1));
        list.setEmptyView(empty);
        panel.addView(content,new LinearLayout.LayoutParams(-1,0,1));
        adapter = new BaseAdapter() {
            @Override public int getCount() { return visible.size(); }
            @Override public BrowserDb.Bookmark getItem(int position) { return visible.get(position); }
            @Override public long getItemId(int position) { return getItem(position).id; }
            @Override public boolean hasStableIds() { return true; }
            @Override public View getView(int position,View recycled,ViewGroup parent) {
                Row row = recycled instanceof Row ? (Row) recycled : new Row();
                row.bind(getItem(position));
                return row;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent,view,position,id) -> openOrSelect(visible.get(position)));
        list.setOnItemLongClickListener((parent,view,position,id) -> {
            BrowserDb.Bookmark item = visible.get(position);
            if (selecting) openOrSelect(item);
            else options(view,item);
            return true;
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s,int start,int count,int after) { }
            @Override public void onTextChanged(CharSequence s,int start,int before,int count) {
                empty.setText(s.length() == 0 ? "暂无书签" : "没有匹配的书签");
                filter();
            }
            @Override public void afterTextChanged(Editable s) { }
        });
        empty.setText("暂无书签");
        action = activity.control("添加书签","添加或删除书签",() -> {
            if (selecting) confirmDelete(new HashSet<>(selected));
            else edit(null);
        });
        panel.addView(action,new LinearLayout.LayoutParams(-1,dp(52)));
        reload();
        updateSelection();
        dialog.setContentView(panel);
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(dialog.getWindow(),false);
        dialog.getWindow().setStatusBarColor(android.graphics.Color.TRANSPARENT);
        androidx.core.view.WindowCompat.getInsetsController(dialog.getWindow(),panel).setAppearanceLightStatusBars(true);
        dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        panel.requestFocus();
        dialog.show();
        dialog.getWindow().setLayout(-1,-1);
    }

    private void reload() {
        bookmarks = activity.db.bookmarks();
        filter();
    }

    private void filter() {
        String query = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        visible.clear();
        for (BrowserDb.Bookmark item : bookmarks) {
            if (title(item).toLowerCase(Locale.ROOT).contains(query) || item.url.toLowerCase(Locale.ROOT).contains(query)) {
                visible.add(item);
            }
        }
        adapter.notifyDataSetChanged();
    }

    private void openOrSelect(BrowserDb.Bookmark item) {
        if (selecting) {
            if (!selected.add(item.id)) selected.remove(item.id);
            updateSelection();
        } else if (MainActivity.http(item.url)) {
            dialog.dismiss();
            activity.web.loadUrl(item.url);
        }
    }

    private void options(View anchor,BrowserDb.Bookmark item) {
        PopupMenu menu = new PopupMenu(activity,anchor,Gravity.END);
        String[] labels = {"在后台标签页打开","复制网址","编辑书签","删除书签","多选"};
        for (int i = 0; i < labels.length; i++) menu.getMenu().add(0,i,i,labels[i]);
        menu.setOnMenuItemClickListener(option -> {
            switch (option.getItemId()) {
                case 0:
                    if (MainActivity.http(item.url)) activity.newTab(item.url,false);
                    break;
                case 1:
                    ((ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE))
                            .setPrimaryClip(ClipData.newPlainText("书签网址",item.url));
                    break;
                case 2: edit(item); break;
                case 3: confirmDelete(Collections.singleton(item.id)); break;
                case 4: setSelecting(true); openOrSelect(item); break;
                default: return false;
            }
            return true;
        });
        menu.show();
    }

    private void setSelecting(boolean enabled) {
        selecting = enabled;
        selected.clear();
        updateSelection();
    }

    private void updateSelection() {
        heading.setText(selecting ? "已选 " + selected.size() + " 项" : "书签");
        selection.setText(selecting ? "完成" : "多选");
        action.setText(selecting ? "删除所选" : "添加书签");
        action.setEnabled(!selecting || !selected.isEmpty());
        adapter.notifyDataSetChanged();
    }

    private void confirmDelete(Collection<Long> ids) {
        new AlertDialog.Builder(activity).setMessage("删除选中的 " + ids.size() + " 条书签？")
                .setNegativeButton("取消",null).setPositiveButton("删除",(d,w) -> {
                    activity.db.deleteBookmarks(ids);
                    activity.scheduleSync();
                    setSelecting(false);
                    reload();
                }).show();
    }

    private void edit(BrowserDb.Bookmark item) {
        LinearLayout form = activity.form();
        String pageUrl = activity.web.getUrl();
        boolean webPage = MainActivity.http(pageUrl);
        EditText title = activity.field(form,"标题",item == null ? (webPage ? activity.web.getTitle() : "") : item.title,false);
        EditText url = activity.field(form,"网址",item == null ? (webPage ? pageUrl : "") : item.url,false);
        url.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        AlertDialog edit = new AlertDialog.Builder(activity).setTitle(item == null ? "添加书签" : "编辑书签")
                .setView(form).setNegativeButton("取消",null).setPositiveButton("保存",null).show();
        edit.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String address = url.getText().toString().trim();
            if (!MainActivity.http(address) || TextUtils.isEmpty(Uri.parse(address).getHost())) {
                url.setError("请输入完整的 HTTP 或 HTTPS 网址");
                return;
            }
            String name = title.getText().toString().trim();
            if (item == null) activity.db.addBookmark(name,address);
            else activity.db.updateBookmark(item.id,name,address);
            activity.scheduleSync();
            edit.dismiss();
            reload();
        });
    }

    private String title(BrowserDb.Bookmark item) { return TextUtils.isEmpty(item.title) ? item.url : item.title; }
    private int dp(int value) { return activity.dp(value); }

    private TextView text(String label,int size,int color) {
        TextView view = new TextView(activity);
        view.setText(label);
        view.setTextColor(color);
        view.setTextSize(size);
        return view;
    }

    private final class Row extends LinearLayout {
        private final TextView icon;
        private final TextView name;
        private final TextView address;
        private final Button more;

        Row() {
            super(BookmarkPage.this.activity);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(16),dp(8),dp(8),dp(8));
            setMinimumHeight(dp(64));
            icon = text("",16,0xff235e51);
            icon.setGravity(Gravity.CENTER);
            icon.setBackground(activity.rounded(0xffedf3ef,10));
            addView(icon,new LinearLayout.LayoutParams(dp(36),dp(36)));
            LinearLayout labels = new LinearLayout(activity);
            labels.setOrientation(VERTICAL);
            labels.setPadding(dp(12),0,dp(8),0);
            name = text("",16,TEXT);
            address = text("",13,SECONDARY);
            for (TextView label : new TextView[]{name,address}) {
                label.setSingleLine(true);
                label.setEllipsize(TextUtils.TruncateAt.END);
                labels.addView(label);
            }
            addView(labels,new LinearLayout.LayoutParams(0,-2,1));
            more = activity.control("⋮","书签操作",() -> {});
            more.setFocusable(false);
            addView(more,new LinearLayout.LayoutParams(dp(48),dp(48)));
        }

        void bind(BrowserDb.Bookmark item) {
            String host = Uri.parse(item.url).getHost();
            String initial = TextUtils.isEmpty(host) ? "·" : host.substring(0,1).toUpperCase(Locale.ROOT);
            icon.setText(selecting ? (selected.contains(item.id) ? "✓" : "○") : initial);
            name.setText(title(item));
            address.setText(item.url);
            more.setVisibility(selecting ? View.GONE : View.VISIBLE);
            more.setOnClickListener(v -> options(more,item));
        }
    }
}
