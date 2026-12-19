package com.mehal.lookscamera;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager2.widget.ViewPager2;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The app's own gallery: a grid of everything shot with Looks Camera, and a full-screen viewer to swipe through. */
public class GalleryActivity extends ComponentActivity {

    static final class Item {
        final Uri uri;
        final boolean video;
        final long when;
        Item(Uri uri, boolean video, long when) { this.uri = uri; this.video = video; this.when = when; }
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final List<Item> items = new ArrayList<>();
    private RecyclerView grid;
    private View viewer, empty;
    private ViewPager2 pager;
    private TextView title;
    private OnBackPressedCallback closeViewer;
    private VideoView playing;

    private final ActivityResultLauncher<String[]> askAccess =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), r -> reload());
    private final ActivityResultLauncher<IntentSenderRequest> askDelete =
            registerForActivityResult(new ActivityResultContracts.StartIntentSenderForResult(), r -> reload());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.gallery);
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.galleryRoot), (v, in) -> {
            Insets s = in.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(s.left, s.top, s.right, s.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        grid = findViewById(R.id.grid);
        viewer = findViewById(R.id.viewer);
        pager = findViewById(R.id.pager);
        empty = findViewById(R.id.empty);
        title = findViewById(R.id.galleryTitle);

        grid.setLayoutManager(new GridLayoutManager(this, 3));
        grid.setAdapter(new GridAdapter());
        pager.setAdapter(new PageAdapter());
        pager.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
            @Override
            public void onPageSelected(int i) {
                stopVideo();
            }
        });

        closeViewer = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                showGrid();
            }
        };
        getOnBackPressedDispatcher().addCallback(this, closeViewer);
        findViewById(R.id.galleryBack).setOnClickListener(v -> finish());
        findViewById(R.id.viewerBack).setOnClickListener(v -> showGrid());
        findViewById(R.id.share).setOnClickListener(v -> share());
        findViewById(R.id.delete).setOnClickListener(v -> delete());

        String[] need = Build.VERSION.SDK_INT >= 33
                ? new String[]{Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO}
                : new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
        if (b == null && checkSelfPermission(need[0]) != PackageManager.PERMISSION_GRANTED) askAccess.launch(need);
    }

    @Override
    protected void onStart() {
        super.onStart();
        reload();
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopVideo();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        pool.shutdown();
    }

    private void background(Runnable r) {
        if (!pool.isShutdown()) pool.execute(r);
    }

    /** Everything this app has saved, newest first. */
    static List<Item> load(Context c) {
        List<Item> out = new ArrayList<>();
        query(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/Looks Camera%", false, out);
        query(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/Looks Camera%", true, out);
        Collections.sort(out, (x, y) -> Long.compare(y.when, x.when));
        return out;
    }

    private static void query(Context c, Uri base, String path, boolean video, List<Item> out) {
        String[] cols = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED};
        try (Cursor q = c.getContentResolver().query(base, cols, MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                new String[]{path}, MediaStore.MediaColumns._ID + " DESC")) {
            while (q != null && q.moveToNext()) {
                out.add(new Item(ContentUris.withAppendedId(base, q.getLong(0)), video, q.getLong(1)));
            }
        } catch (Exception ignored) {
        }
    }

    private void reload() {
        background(() -> {
            List<Item> now = load(this);
            ui.post(() -> {
                if (isDestroyed()) return;
                empty.setVisibility(now.isEmpty() ? View.VISIBLE : View.GONE);
                boolean same = now.size() == items.size();
                for (int i = 0; same && i < now.size(); i++) same = now.get(i).uri.equals(items.get(i).uri);
                if (same) return;
                stopVideo();
                int at = pager.getCurrentItem();
                items.clear();
                items.addAll(now);
                title.setText(items.isEmpty() ? "Gallery" : "Gallery  ·  " + items.size());
                grid.getAdapter().notifyDataSetChanged();
                pager.getAdapter().notifyDataSetChanged();
                if (items.isEmpty()) showGrid();
                else pager.setCurrentItem(Math.min(at, items.size() - 1), false);
            });
        });
    }

    private void open(int i) {
        pager.setCurrentItem(i, false);
        viewer.setVisibility(View.VISIBLE);
        closeViewer.setEnabled(true);
    }

    private void showGrid() {
        stopVideo();
        viewer.setVisibility(View.GONE);
        closeViewer.setEnabled(false);
        if (!items.isEmpty()) grid.scrollToPosition(pager.getCurrentItem());
    }

    private Item current() {
        int i = pager.getCurrentItem();
        return i >= 0 && i < items.size() ? items.get(i) : null;
    }

    private void share() {
        Item it = current();
        if (it == null) return;
        Intent send = new Intent(Intent.ACTION_SEND).setType(it.video ? "video/mp4" : "image/jpeg")
                .putExtra(Intent.EXTRA_STREAM, it.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri(null, it.uri));
        startActivity(Intent.createChooser(send, null));
    }

    private void delete() {
        Item it = current();
        if (it == null) return;
        stopVideo();
        if (Build.VERSION.SDK_INT >= 30) {
            // Android asks to confirm, then keeps it in the phone's trash for 30 days.
            askDelete.launch(new IntentSenderRequest.Builder(MediaStore.createTrashRequest(
                    getContentResolver(), Collections.singletonList(it.uri), true).getIntentSender()).build());
            return;
        }
        new AlertDialog.Builder(this)
                .setMessage(it.video ? "Delete this video?" : "Delete this photo?")
                .setPositiveButton("Delete", (d, w) -> {
                    try {
                        getContentResolver().delete(it.uri, null, null);
                    } catch (android.app.RecoverableSecurityException e) {
                        // Taken before a reinstall: Android wants its own OK first, then Delete works.
                        askDelete.launch(new IntentSenderRequest.Builder(
                                e.getUserAction().getActionIntent().getIntentSender()).build());
                    } catch (Exception e) {
                        Toast.makeText(this, "Couldn't delete it.", Toast.LENGTH_SHORT).show();
                    }
                    reload();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void stopVideo() {
        VideoView v = playing;
        if (v == null) return;
        playing = null;
        v.stopPlayback();
        ViewGroup page = (ViewGroup) v.getParent();
        if (page != null) {
            page.removeView(v);
            page.getChildAt(1).setVisibility(View.VISIBLE);
        }
    }

    private void play(FrameLayout page, Item it) {
        stopVideo();
        VideoView v = new VideoView(this);
        page.addView(v, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        page.getChildAt(1).setVisibility(View.GONE);
        v.setMediaController(new MediaController(this));
        v.setOnCompletionListener(p -> stopVideo());
        v.setOnErrorListener((p, what, extra) -> {
            stopVideo();
            Toast.makeText(this, "Couldn't play this video.", Toast.LENGTH_SHORT).show();
            return true;
        });
        playing = v;
        v.setVideoURI(it.uri);
        v.start();
    }

    private static final class Holder extends RecyclerView.ViewHolder {
        final ImageView img;
        final TextView play;
        Holder(View v, ImageView img, TextView play) { super(v); this.img = img; this.play = play; }
    }

    private TextView playBadge(int sizeDp, float textSp) {
        int size = Math.round(sizeDp * getResources().getDisplayMetrics().density);
        TextView t = new TextView(this);
        t.setText("▶");
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(textSp);
        t.setGravity(Gravity.CENTER);
        t.setBackgroundResource(R.drawable.round_btn);
        t.setLayoutParams(new FrameLayout.LayoutParams(size, size, Gravity.CENTER));
        return t;
    }

    private final class GridAdapter extends RecyclerView.Adapter<Holder> {
        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            int gap = Math.round(getResources().getDisplayMetrics().density);
            FrameLayout cell = new FrameLayout(GalleryActivity.this) {
                @Override
                protected void onMeasure(int w, int h) {
                    int side = MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(w), MeasureSpec.EXACTLY);
                    super.onMeasure(side, side); // square
                }
            };
            cell.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
            cell.setPadding(gap, gap, gap, gap);
            ImageView img = new ImageView(GalleryActivity.this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setBackgroundColor(0xFF1A1A1A);
            cell.addView(img, new FrameLayout.LayoutParams(-1, -1));
            TextView play = playBadge(34, 13);
            cell.addView(play);
            Holder h = new Holder(cell, img, play);
            cell.setOnClickListener(v -> {
                int i = h.getBindingAdapterPosition();
                if (i != RecyclerView.NO_POSITION) open(i);
            });
            return h;
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int i) {
            Item it = items.get(i);
            h.play.setVisibility(it.video ? View.VISIBLE : View.GONE);
            h.img.setImageDrawable(null);
            h.img.setTag(it.uri);
            background(() -> {
                if (h.img.getTag() != it.uri) return; // scrolled past already
                try {
                    Bitmap b = getContentResolver().loadThumbnail(it.uri, new Size(360, 360), null);
                    ui.post(() -> { if (h.img.getTag() == it.uri) h.img.setImageBitmap(b); });
                } catch (Exception ignored) {
                }
            });
        }

        @Override
        public int getItemCount() {
            return items.size();
        }
    }

    private final class PageAdapter extends RecyclerView.Adapter<Holder> {
        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            FrameLayout page = new FrameLayout(GalleryActivity.this);
            page.setLayoutParams(new RecyclerView.LayoutParams(-1, -1));
            ZoomImageView img = new ZoomImageView(GalleryActivity.this);
            page.addView(img, new FrameLayout.LayoutParams(-1, -1));
            TextView badge = playBadge(72, 28);
            page.addView(badge);
            Holder h = new Holder(page, img, badge);
            badge.setOnClickListener(v -> {
                int i = h.getBindingAdapterPosition();
                if (i != RecyclerView.NO_POSITION) play(page, items.get(i));
            });
            return h;
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int i) {
            Item it = items.get(i);
            h.play.setVisibility(it.video ? View.VISIBLE : View.GONE);
            h.img.setImageDrawable(null);
            h.img.setTag(it.uri);
            background(() -> {
                try {
                    if (it.video) {
                        Bitmap b = getContentResolver().loadThumbnail(it.uri, new Size(1280, 1280), null);
                        ui.post(() -> { if (h.img.getTag() == it.uri) h.img.setImageBitmap(b); });
                        return;
                    }
                    // Big enough to pinch into, small enough to keep several in memory.
                    Drawable d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(getContentResolver(), it.uri), (dec, info, src) -> {
                        int w = info.getSize().getWidth(), ht = info.getSize().getHeight(), m = Math.max(w, ht);
                        if (m > 3000) dec.setTargetSize(w * 3000 / m, ht * 3000 / m);
                    });
                    ui.post(() -> { if (h.img.getTag() == it.uri) h.img.setImageDrawable(d); });
                } catch (Exception ignored) {
                }
            });
        }

        @Override
        public void onViewRecycled(@NonNull Holder h) {
            h.img.setTag(null);
            h.img.setImageDrawable(null);
        }

        @Override
        public int getItemCount() {
            return items.size();
        }
    }
}
