package hk.chris.proxy;

import android.content.ClipboardManager;
import android.content.ClipData;
import android.content.Context;
import android.widget.Button;
import android.widget.Toast;
import android.text.InputType;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.LinkedHashMap;
import java.util.Map;

final class ManualNodeForm extends LinearLayout {
    private final ProxyProfile.Type type;
    private CheckBox insecure;
    private final Map<String, EditText> inputs = new LinkedHashMap<>();
    private final Map<String, Spinner> choices = new LinkedHashMap<>();
    private final Map<String, LinearLayout> rows = new LinkedHashMap<>();

    ManualNodeForm(Context context, ProxyProfile.Type type, boolean warp) {
        super(context);
        this.type = type;
        setOrientation(VERTICAL);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        setPadding(pad, pad / 2, pad, pad / 2);
        setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        setFocusableInTouchMode(true);
        if (warp) {
            Button paste = new Button(context);
            paste.setText("從剪貼簿填入 WARP WireGuard 設定");
            paste.setOnClickListener(v -> pasteWarp());
            addView(paste);
        }
        input("name", "節點名稱（選填）", "", warp ? "Cloudflare WARP" : "", false);
        input("host", "伺服器", "網域或 IP", warp ? "engage.cloudflareclient.com" : "", false);
        numeric("port", "連接埠", warp ? "2408" : type == ProxyProfile.Type.WIREGUARD ? "51820"
                : type == ProxyProfile.Type.SHADOWSOCKS ? "" : "443");
        switch (type) {
            case VLESS:
                input("uuid", "UUID", "", "", true);
                Spinner security = choice("security", "連線安全性", "tls", "reality", "none");
                Spinner transport = choice("type", "傳輸方式", "tcp", "ws", "grpc");
                input("sni", "伺服器名稱 SNI（選填）", "", "", false);
                input("fp", "TLS 指紋（選填）", "例如 chrome", "", false);
                choice("flow", "Flow", "預設", "xtls-rprx-vision");
                input("pbk", "REALITY 公鑰", "", "", false);
                input("sid", "Short ID（選填）", "", "", false);
                input("path", "WebSocket 路徑", "/", "/", false);
                input("hostHeader", "WebSocket Host（選填）", "", "", false);
                input("serviceName", "gRPC 服務名稱（選填）", "", "", false);
                AdapterView.OnItemSelectedListener listener = new AdapterView.OnItemSelectedListener() {
                    public void onItemSelected(AdapterView<?> parent, View view, int position, long id) { updateVless(); }
                    public void onNothingSelected(AdapterView<?> parent) {}
                };
                insecureOption();
                security.setOnItemSelectedListener(listener);
                transport.setOnItemSelectedListener(listener);
                updateVless();
                break;
            case SHADOWSOCKS:
                choice("method", "加密方式", "aes-256-gcm", "aes-128-gcm", "chacha20-ietf-poly1305",
                        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305");
                input("password", "密碼", "", "", true);
                break;
            case HY2:
                input("password", "驗證密碼", "", "", true);
                input("sni", "伺服器名稱 SNI（選填）", "", "", false);
                input("alpn", "ALPN（選填）", "多個值以逗號分隔", "", false);
                input("obfs-password", "Salamander 混淆密碼（選填）", "", "", true);
                insecureOption();
                break;
            case WIREGUARD:
                input("address", "本機介面位址", "例 10.0.0.2/32", warp ? "172.16.0.2/32" : "", false);
                input("private", "本機私鑰", "", "", true);
                input("public", "對端公鑰", "", "", false);
                if (warp) {
                    input("reserved", "Reserved（選填）", "例如 1,2,3 或 AQID", "", false);
                    numeric("mtu", "MTU", "1280");
                }
                input("psk", "預共享金鑰（選填）", "", "", true);
                input("allowed", "Allowed IPs", "", "0.0.0.0/0, ::/0", false);
                numeric("keepalive", "Persistent Keepalive（秒，選填）", "");
                break;
        }
    }

    private void pasteWarp() {
        ClipboardManager clipboard = getContext().getSystemService(ClipboardManager.class);
        ClipData clip = clipboard == null ? null : clipboard.getPrimaryClip();
        CharSequence text = clip == null || clip.getItemCount() == 0 ? null : clip.getItemAt(0).getText();
        try {
            if (text == null || text.length() > 65536) throw new IllegalArgumentException("請先複製 WARP WireGuard 設定");
            Map<String, String> fields = WarpConfig.fields(text.toString());
            ManualNodeConfig.build(type, fields);
            for (Map.Entry<String, String> entry : fields.entrySet()) {
                inputs.get(entry.getKey()).setText(entry.getValue());
            }
            Toast.makeText(getContext(), "已填入，請核對後儲存", Toast.LENGTH_SHORT).show();
        } catch (IllegalArgumentException error) {
            Toast.makeText(getContext(), error.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    String rawConfig() {
        Map<String, String> values = new LinkedHashMap<>();
        for (Map.Entry<String, EditText> entry : inputs.entrySet()) {
            if (rows.get(entry.getKey()).getVisibility() == VISIBLE) {
                values.put(entry.getKey(), entry.getValue().getText().toString());
            }
        }
        for (Map.Entry<String, Spinner> entry : choices.entrySet()) {
            Spinner spinner = entry.getValue();
            if (rows.get(entry.getKey()).getVisibility() == VISIBLE) {
                values.put(entry.getKey(), spinner.getSelectedItem().toString());
            }
        }
        if (insecure != null && insecure.getVisibility() == VISIBLE && insecure.isChecked()) values.put("insecure", "1");
        if ("預設".equals(values.get("flow"))) values.remove("flow");
        if (inputs.containsKey("reserved")) values.put("via", WarpConfig.DIRECT);
        return ManualNodeConfig.build(type, values);
    }

    private void insecureOption() {
        insecure = new CheckBox(getContext());
        insecure.setText("停用 TLS 憑證驗證");
        addView(insecure);
    }

    private void updateVless() {
        String security = choices.get("security").getSelectedItem().toString();
        String transport = choices.get("type").getSelectedItem().toString();
        insecure.setVisibility(security.equals("tls") ? VISIBLE : GONE);
        visible(!security.equals("none"), "sni", "fp");
        visible(!security.equals("none") && transport.equals("tcp"), "flow");
        visible(security.equals("reality"), "pbk", "sid");
        visible(transport.equals("ws"), "path", "hostHeader");
        visible(transport.equals("grpc"), "serviceName");
    }

    private void visible(boolean show, String... keys) {
        for (String key : keys) rows.get(key).setVisibility(show ? VISIBLE : GONE);
    }

    private void numeric(String key, String label, String initial) {
        input(key, label, "", initial, false).setInputType(InputType.TYPE_CLASS_NUMBER);
    }

    private EditText input(String key, String label, String hint, String initial, boolean secret) {
        EditText editor = new EditText(getContext());
        editor.setSingleLine(true);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        editor.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        editor.setSaveEnabled(false);
        editor.setHint(hint);
        editor.setText(initial);
        inputs.put(key, editor);
        row(key, label, editor);
        return editor;
    }

    private Spinner choice(String key, String label, String... items) {
        Spinner spinner = new Spinner(getContext());
        spinner.setAdapter(new ArrayAdapter<>(getContext(), android.R.layout.simple_spinner_dropdown_item, items));
        choices.put(key, spinner);
        row(key, label, spinner);
        return spinner;
    }

    private void row(String key, String label, View control) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(VERTICAL);
        TextView title = new TextView(getContext());
        title.setText(label);
        control.setId(View.generateViewId());
        title.setLabelFor(control.getId());
        row.addView(title);
        row.addView(control);
        rows.put(key, row);
        addView(row);
    }
}
