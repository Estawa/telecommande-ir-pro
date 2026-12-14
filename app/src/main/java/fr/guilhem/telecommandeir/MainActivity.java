package fr.guilhem.telecommandeir;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.ConsumerIrManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Télécommande IR Pro by C. Guilhem
 * Remplace une télécommande infrarouge perdue (lasers de façade, guirlandes…)
 * grâce à l'émetteur infrarouge du téléphone, protocole NEC.
 */
public class MainActivity extends Activity {

    static final String VERSION = "1.0";

    // Touches de la télécommande : clé interne, nom par défaut
    static final String[][] KEYS = {
            {"power", "Marche / Arrêt"},
            {"red", "Rouge"},
            {"green", "Vert"},
            {"both", "Rouge + Vert"},
            {"flash", "Clignotant"},
            {"timer", "Minuteur"},
            {"c1", "Perso 1"},
            {"c2", "Perso 2"},
    };

    // Adresses NEC les plus courantes sur les télécommandes premier prix
    static final int[] COMMON_ADDR = {0x00, 0x01, 0x02, 0x03, 0x04, 0x08, 0x10, 0x20,
            0x40, 0x80, 0x7F, 0xEF, 0xFE, 0xFF};

    ConsumerIrManager ir;
    boolean hasIr;
    SharedPreferences prefs;
    final Handler handler = new Handler(Looper.getMainLooper());
    final ExecutorService sender = Executors.newSingleThreadExecutor();

    LinearLayout content;
    Button tabRemote, tabScan, tabNotice;

    // État du scan
    final List<int[]> scanList = new ArrayList<>();
    int scanIndex = 0;
    boolean scanning = false;
    int intervalMs = 500;
    int scanMode = 0; // 0 rapide, 1 complet, 2 perso
    String customAddr = "00";
    TextView scanStatus, scanDetail;
    ProgressBar scanBar;
    Button btnStart;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("telecommande", MODE_PRIVATE);
        intervalMs = prefs.getInt("interval", 500);
        try {
            ir = (ConsumerIrManager) getSystemService(Context.CONSUMER_IR_SERVICE);
            hasIr = ir != null && ir.hasIrEmitter();
        } catch (Exception e) {
            hasIr = false;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#121212"));

        TextView title = new TextView(this);
        title.setText("Télécommande IR Pro");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(dp(16), dp(16), dp(16), 0);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("by C. Guilhem — v" + VERSION);
        sub.setTextColor(Color.parseColor("#9E9E9E"));
        sub.setTextSize(13);
        sub.setPadding(dp(16), 0, dp(16), dp(8));
        root.addView(sub);

        if (!hasIr) {
            TextView warn = new TextView(this);
            warn.setText("⚠ Ce téléphone n'a pas d'émetteur infrarouge détecté. "
                    + "L'appli ne pourra rien envoyer au laser.");
            warn.setTextColor(Color.WHITE);
            warn.setBackgroundColor(Color.parseColor("#B71C1C"));
            warn.setPadding(dp(16), dp(10), dp(16), dp(10));
            root.addView(warn);
        }

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setPadding(dp(8), dp(4), dp(8), dp(4));
        tabRemote = tabButton("Télécommande");
        tabScan = tabButton("Recherche");
        tabNotice = tabButton("Notice");
        tabs.addView(tabRemote);
        tabs.addView(tabScan);
        tabs.addView(tabNotice);
        root.addView(tabs);

        ScrollView scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(12), dp(8), dp(12), dp(24));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        tabRemote.setOnClickListener(v -> showRemote());
        tabScan.setOnClickListener(v -> showScan());
        tabNotice.setOnClickListener(v -> showNotice());

        if (hasAnyCode()) showRemote(); else showScan();
    }

    @Override
    protected void onPause() {
        super.onPause();
        pauseScan();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        sender.shutdownNow();
    }

    // ------------------------------------------------------------------ NEC

    /** Trame NEC complète en microsecondes (impulsion / pause alternées). */
    static int[] necPattern(int address, int command) {
        int a0, a1;
        if (address > 0xFF) { // NEC étendu : adresse sur 16 bits
            a0 = address & 0xFF;
            a1 = (address >> 8) & 0xFF;
        } else {
            a0 = address & 0xFF;
            a1 = (~address) & 0xFF;
        }
        int c0 = command & 0xFF;
        int c1 = (~command) & 0xFF;
        int[] bytes = {a0, a1, c0, c1};
        int[] p = new int[2 + 64 + 1];
        int i = 0;
        p[i++] = 9000;
        p[i++] = 4500;
        for (int b : bytes) {
            for (int bit = 0; bit < 8; bit++) {
                p[i++] = 560;
                p[i++] = ((b >> bit) & 1) == 1 ? 1690 : 560;
            }
        }
        p[i] = 560;
        return p;
    }

    void send(final int address, final int command) {
        if (!hasIr) {
            toast("Pas d'émetteur infrarouge sur ce téléphone");
            return;
        }
        final int[] pattern = necPattern(address, command);
        sender.execute(() -> {
            try {
                ir.transmit(38000, pattern);
            } catch (Exception e) {
                handler.post(() -> toast("Erreur d'envoi : " + e.getMessage()));
            }
        });
    }

    // ---------------------------------------------------------- Télécommande

    void showRemote() {
        selectTab(tabRemote);
        content.removeAllViews();

        content.addView(info("Appuie sur une touche pour l'envoyer au laser. "
                + "Appui long : renommer ou effacer la touche. "
                + "Une touche grise n'a pas encore de code : trouve-le dans « Recherche »."));

        LinearLayout row = null;
        for (int k = 0; k < KEYS.length; k++) {
            if (k % 2 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                content.addView(row);
            }
            final String key = KEYS[k][0];
            final int cmd = prefs.getInt("cmd_" + key, -1);
            final int addr = prefs.getInt("addr_" + key, 0);
            String label = labelOf(key);
            Button b = new Button(this);
            b.setAllCaps(false);
            b.setTextSize(17);
            b.setMinHeight(dp(86));
            if (cmd >= 0) {
                b.setText(label + "\n" + codeText(addr, cmd));
                b.setTextColor(Color.WHITE);
                b.setBackground(round(colorFor(key)));
            } else {
                b.setText(label + "\n(pas de code)");
                b.setTextColor(Color.parseColor("#BDBDBD"));
                b.setBackground(round(Color.parseColor("#333333")));
            }
            b.setOnClickListener(v -> {
                if (cmd < 0) {
                    toast("Pas encore de code pour « " + labelOf(key) + " » : va dans Recherche");
                } else {
                    send(addr, cmd);
                    toast(labelOf(key) + " envoyé");
                }
            });
            b.setOnLongClickListener(v -> {
                keyMenu(key);
                return true;
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(6), dp(6), dp(6), dp(6));
            row.addView(b, lp);
        }
    }

    void keyMenu(final String key) {
        String[] items = {"Renommer la touche", "Effacer le code", "Annuler"};
        new AlertDialog.Builder(this)
                .setTitle(labelOf(key))
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        final EditText et = new EditText(this);
                        et.setText(labelOf(key));
                        new AlertDialog.Builder(this)
                                .setTitle("Nouveau nom")
                                .setView(et)
                                .setPositiveButton("OK", (d2, w2) -> {
                                    prefs.edit().putString("label_" + key,
                                            et.getText().toString().trim()).apply();
                                    showRemote();
                                })
                                .setNegativeButton("Annuler", null)
                                .show();
                    } else if (which == 1) {
                        prefs.edit().remove("cmd_" + key).remove("addr_" + key).apply();
                        showRemote();
                    }
                })
                .show();
    }

    // ------------------------------------------------------------- Recherche

    void showScan() {
        selectTab(tabScan);
        content.removeAllViews();

        content.addView(info("1. Pose le téléphone face au laser (à moins de 2 m), dans le noir.\n"
                + "2. Lance la recherche : l'appli essaie les codes un par un.\n"
                + "3. Dès que le laser réagit (il s'allume, change de couleur…), appuie sur "
                + "« Il a réagi ! ».\n"
                + "4. Le laser réagit avec un petit retard : recule de 1 à 3 codes avec « ◀ » "
                + "et renvoie-les un par un pour trouver le bon.\n"
                + "5. Enregistre-le sur une touche de la télécommande."));

        content.addView(label("Type de recherche"));
        RadioGroup rg = new RadioGroup(this);
        String[] modes = {
                "Rapide : adresse 00 (256 codes) — la plus fréquente",
                "Complète : 14 adresses courantes (3 584 codes)",
                "Adresse personnalisée"};
        for (int i = 0; i < modes.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setId(100 + i);
            rb.setText(modes[i]);
            rb.setTextColor(Color.WHITE);
            rg.addView(rb);
        }
        rg.check(100 + scanMode);
        content.addView(rg);

        final EditText addrField = new EditText(this);
        addrField.setHint("Adresse en hexadécimal (ex. 00, 80, 7F00)");
        addrField.setText(customAddr);
        addrField.setTextColor(Color.WHITE);
        addrField.setHintTextColor(Color.GRAY);
        addrField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        addrField.setVisibility(scanMode == 2 ? View.VISIBLE : View.GONE);
        content.addView(addrField);

        rg.setOnCheckedChangeListener((group, id) -> {
            pauseScan();
            scanMode = id - 100;
            addrField.setVisibility(scanMode == 2 ? View.VISIBLE : View.GONE);
            scanList.clear();
            scanIndex = 0;
            refreshScanStatus();
        });

        final TextView speed = label("");
        content.addView(speed);
        SeekBar sb = new SeekBar(this);
        sb.setMax(1350); // 150 à 1500 ms
        sb.setProgress(intervalMs - 150);
        speed.setText("Délai entre deux codes : " + intervalMs + " ms");
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean u) {
                intervalMs = 150 + p;
                speed.setText("Délai entre deux codes : " + intervalMs + " ms");
            }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) {
                prefs.edit().putInt("interval", intervalMs).apply();
            }
        });
        content.addView(sb);

        scanStatus = new TextView(this);
        scanStatus.setTextColor(Color.WHITE);
        scanStatus.setTextSize(20);
        scanStatus.setTypeface(Typeface.DEFAULT_BOLD);
        scanStatus.setPadding(0, dp(12), 0, 0);
        content.addView(scanStatus);

        scanDetail = new TextView(this);
        scanDetail.setTextColor(Color.parseColor("#BDBDBD"));
        scanDetail.setTextSize(15);
        content.addView(scanDetail);

        scanBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        content.addView(scanBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(24)));

        btnStart = bigButton("▶ Démarrer la recherche", "#1565C0");
        btnStart.setOnClickListener(v -> {
            if (scanning) {
                pauseScan();
            } else {
                customAddr = addrField.getText().toString().trim();
                if (!buildListIfNeeded()) return;
                startScan();
            }
        });
        content.addView(btnStart);

        Button found = bigButton("✋ Il a réagi !", "#2E7D32");
        found.setOnClickListener(v -> {
            pauseScan();
            toast("Recule de 1 à 3 codes avec ◀ et renvoie-les un par un");
        });
        content.addView(found);

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        Button prev = smallButton("◀ Précédent");
        Button again = smallButton("Renvoyer");
        Button next = smallButton("Suivant ▶");
        nav.addView(prev, weight());
        nav.addView(again, weight());
        nav.addView(next, weight());
        content.addView(nav);

        prev.setOnClickListener(v -> step(-1));
        next.setOnClickListener(v -> step(1));
        again.setOnClickListener(v -> step(0));

        Button save = bigButton("💾 Enregistrer ce code sur une touche…", "#6A1B9A");
        save.setOnClickListener(v -> saveCurrent());
        content.addView(save);

        Button restart = smallButton("Recommencer depuis le début");
        restart.setOnClickListener(v -> {
            pauseScan();
            scanIndex = 0;
            refreshScanStatus();
        });
        content.addView(restart);

        refreshScanStatus();
    }

    boolean buildListIfNeeded() {
        if (!scanList.isEmpty()) return true;
        int[] addrs;
        if (scanMode == 0) {
            addrs = new int[]{0x00};
        } else if (scanMode == 1) {
            addrs = COMMON_ADDR;
        } else {
            try {
                int a = Integer.parseInt(customAddr, 16);
                if (a < 0 || a > 0xFFFF) throw new NumberFormatException();
                addrs = new int[]{a};
            } catch (NumberFormatException e) {
                toast("Adresse invalide : 2 ou 4 caractères hexadécimaux (0-9, A-F)");
                return false;
            }
        }
        for (int a : addrs) {
            for (int c = 0; c < 256; c++) scanList.add(new int[]{a, c});
        }
        scanIndex = 0;
        return true;
    }

    final Runnable scanTick = new Runnable() {
        @Override
        public void run() {
            if (!scanning) return;
            if (scanIndex >= scanList.size()) {
                pauseScan();
                toast("Recherche terminée : aucun code n'a été validé");
                return;
            }
            int[] code = scanList.get(scanIndex);
            send(code[0], code[1]);
            refreshScanStatus();
            scanIndex++;
            handler.postDelayed(this, intervalMs);
        }
    };

    void startScan() {
        if (!hasIr) {
            toast("Pas d'émetteur infrarouge sur ce téléphone");
            return;
        }
        if (scanIndex >= scanList.size()) scanIndex = 0;
        scanning = true;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (btnStart != null) btnStart.setText("⏸ Pause");
        handler.post(scanTick);
    }

    void pauseScan() {
        if (scanning) {
            scanning = false;
            handler.removeCallbacks(scanTick);
            // scanIndex pointe sur le code suivant : on revient sur le dernier envoyé
            if (scanIndex > 0) scanIndex--;
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (btnStart != null) btnStart.setText("▶ Reprendre la recherche");
        refreshScanStatus();
    }

    void step(int delta) {
        pauseScan();
        if (!buildListIfNeeded()) return;
        scanIndex = Math.max(0, Math.min(scanList.size() - 1, scanIndex + delta));
        int[] code = scanList.get(scanIndex);
        send(code[0], code[1]);
        refreshScanStatus();
    }

    void refreshScanStatus() {
        if (scanStatus == null) return;
        int total = scanList.isEmpty() ? (scanMode == 1 ? COMMON_ADDR.length * 256 : 256)
                : scanList.size();
        if (scanList.isEmpty()) {
            scanStatus.setText("Prêt — " + total + " codes à essayer");
            scanDetail.setText("");
            scanBar.setMax(total);
            scanBar.setProgress(0);
            return;
        }
        int shown = Math.min(scanIndex, scanList.size() - 1);
        int[] code = scanList.get(shown);
        scanStatus.setText((scanning ? "Envoi du code " : "Code ") + (shown + 1)
                + " sur " + total);
        scanDetail.setText(codeText(code[0], code[1])
                + (scanning ? "   —   recherche en cours…" : "   —   en pause"));
        scanBar.setMax(total);
        scanBar.setProgress(shown + 1);
    }

    void saveCurrent() {
        if (scanList.isEmpty()) {
            toast("Lance d'abord la recherche");
            return;
        }
        final int[] code = scanList.get(Math.min(scanIndex, scanList.size() - 1));
        String[] names = new String[KEYS.length];
        for (int i = 0; i < KEYS.length; i++) names[i] = labelOf(KEYS[i][0]);
        new AlertDialog.Builder(this)
                .setTitle("Enregistrer " + codeText(code[0], code[1]) + " sur :")
                .setItems(names, (d, which) -> {
                    String key = KEYS[which][0];
                    prefs.edit().putInt("cmd_" + key, code[1])
                            .putInt("addr_" + key, code[0]).apply();
                    toast("Enregistré sur « " + labelOf(key) + " »");
                })
                .setNegativeButton("Annuler", null)
                .show();
    }

    // ---------------------------------------------------------------- Notice

    void showNotice() {
        selectTab(tabNotice);
        pauseScan();
        content.removeAllViews();
        TextView t = new TextView(this);
        t.setTextColor(Color.WHITE);
        t.setTextSize(15);
        t.setLineSpacing(0, 1.15f);
        t.setText(NOTICE);
        content.addView(t);
    }

    static final String NOTICE =
            "TÉLÉCOMMANDE IR PRO — NOTICE (v1.0)\n\n"
            + "À QUOI ÇA SERT\n"
            + "Remplacer une télécommande infrarouge perdue (laser de façade, guirlande, "
            + "projecteur…) grâce à l'émetteur infrarouge du téléphone. L'appli utilise le "
            + "protocole NEC, celui de la grande majorité des télécommandes premier prix.\n\n"
            + "CONDITION\n"
            + "Le téléphone doit avoir un émetteur infrarouge (petit hublot sombre sur le "
            + "dessus, fréquent chez Xiaomi, Redmi, Poco, Honor). Sinon, un bandeau rouge "
            + "le signale en haut de l'écran.\n\n"
            + "ONGLET RECHERCHE\n"
            + "• Type de recherche : Rapide (adresse 00, 256 codes, à essayer en premier), "
            + "Complète (14 adresses courantes, 3 584 codes), ou Adresse personnalisée "
            + "(2 caractères hexadécimaux, ou 4 pour le NEC étendu).\n"
            + "• Délai entre deux codes : de 150 à 1 500 ms (500 ms par défaut). Plus "
            + "c'est lent, plus il est facile de repérer le bon code.\n"
            + "• Démarrer / Pause : lance ou arrête l'envoi automatique. L'écran reste "
            + "allumé pendant la recherche. L'avancement s'affiche (code N sur total, "
            + "adresse et commande, barre de progression).\n"
            + "• Il a réagi ! : arrête la recherche dès que le laser change d'état.\n"
            + "• ◀ Précédent / Renvoyer / Suivant ▶ : envoie un seul code à la fois pour "
            + "trouver exactement le bon (le laser réagit avec un léger retard : reculer "
            + "de 1 à 3 codes).\n"
            + "• Enregistrer ce code sur une touche : range le code trouvé sur une touche "
            + "de la télécommande.\n"
            + "• Recommencer depuis le début : remet le compteur à zéro.\n\n"
            + "ONGLET TÉLÉCOMMANDE\n"
            + "• 8 touches : Marche / Arrêt, Rouge, Vert, Rouge + Vert, Clignotant, "
            + "Minuteur, Perso 1, Perso 2.\n"
            + "• Appui court : envoie le code. Une touche grise n'a pas encore de code.\n"
            + "• Appui long : renommer la touche ou effacer son code.\n"
            + "• Les codes restent enregistrés dans le téléphone.\n\n"
            + "PROCÉDURE CONSEILLÉE\n"
            + "1. Dans le noir, laser branché (LED rouge de veille allumée), téléphone "
            + "posé face au laser à moins de 2 m, hublot infrarouge vers lui.\n"
            + "2. Recherche Rapide à 500 ms. Si rien ne se passe jusqu'au bout, "
            + "recherche Complète.\n"
            + "3. Au premier changement : Il a réagi !, puis ◀ pour retrouver le code.\n"
            + "4. Enregistrer sur « Marche / Arrêt ». Continuer la recherche à partir de "
            + "là pour trouver les autres touches (couleurs, clignotant, minuteur).\n\n"
            + "SI RIEN NE RÉAGIT\n"
            + "Le récepteur infrarouge du laser est peut-être abîmé (oxydation), ou la "
            + "télécommande d'origine n'utilise pas le protocole NEC.\n\n"
            + "HISTORIQUE DES VERSIONS\n"
            + "v1.0 (14/12/2026) : première version — recherche rapide, complète ou "
            + "personnalisée avec avancement détaillé, pas à pas, 8 touches "
            + "personnalisables, notice intégrée.\n";

    // ---------------------------------------------------------------- Outils

    boolean hasAnyCode() {
        for (String[] k : KEYS) if (prefs.getInt("cmd_" + k[0], -1) >= 0) return true;
        return false;
    }

    String labelOf(String key) {
        String def = key;
        for (String[] k : KEYS) if (k[0].equals(key)) def = k[1];
        String s = prefs.getString("label_" + key, def);
        return (s == null || s.isEmpty()) ? def : s;
    }

    static String codeText(int addr, int cmd) {
        String a = addr > 0xFF ? String.format("%04X", addr) : String.format("%02X", addr);
        return "adresse " + a + " · commande " + String.format("%02X", cmd);
    }

    int colorFor(String key) {
        switch (key) {
            case "power": return Color.parseColor("#C62828");
            case "red": return Color.parseColor("#D32F2F");
            case "green": return Color.parseColor("#2E7D32");
            case "both": return Color.parseColor("#8D6E00");
            case "flash": return Color.parseColor("#6A1B9A");
            case "timer": return Color.parseColor("#1565C0");
            default: return Color.parseColor("#455A64");
        }
    }

    void selectTab(Button active) {
        for (Button b : new Button[]{tabRemote, tabScan, tabNotice}) {
            boolean on = b == active;
            b.setBackground(round(Color.parseColor(on ? "#FFB300" : "#2A2A2A")));
            b.setTextColor(on ? Color.BLACK : Color.WHITE);
        }
    }

    Button tabButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(4), 0, dp(4), 0);
        b.setLayoutParams(lp);
        return b;
    }

    Button bigButton(String text, String color) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(17);
        b.setTextColor(Color.WHITE);
        b.setMinHeight(dp(60));
        b.setBackground(round(Color.parseColor(color)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(8), 0, 0);
        b.setLayoutParams(lp);
        return b;
    }

    Button smallButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackground(round(Color.parseColor("#37474F")));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(3), dp(8), dp(3), 0);
        b.setLayoutParams(lp);
        return b;
    }

    LinearLayout.LayoutParams weight() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), dp(8), dp(3), 0);
        return lp;
    }

    TextView info(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.parseColor("#E0E0E0"));
        t.setTextSize(14);
        t.setBackground(round(Color.parseColor("#1E1E1E")));
        t.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        t.setLayoutParams(lp);
        return t;
    }

    TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.parseColor("#FFB300"));
        t.setTextSize(15);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(10), 0, dp(4));
        t.setGravity(Gravity.START);
        return t;
    }

    GradientDrawable round(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(12));
        return g;
    }

    int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
