package com.nandbox.extension;

import com.nandbox.bots.api.Nandbox;
import com.nandbox.bots.api.NandboxClient;
import com.nandbox.bots.api.data.*;
import com.nandbox.bots.api.inmessages.*;
import com.nandbox.bots.api.outmessages.*;
import com.nandbox.bots.api.util.*;
import com.nandbox.extension.ExtensionAdapter;

import java.io.FileInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import net.minidev.json.JSONArray;
import net.minidev.json.JSONObject;

public class ExtensionCustomLogic extends ExtensionAdapter {

    private Nandbox.Api api;

    // Menu identifiers (from provided menu JSON)
    private static final String MENU_ID = "PPTge1k8fZNg8yQ";
    private static final String DISPLAY_CALLBACK = "b_sRhjGzMBQSM8Cux";

    // Supported callbacks
    private static final String CB_DOT = ".";
    private static final String CB_ADD = "+";
    private static final String CB_SUB = "-";
    private static final String CB_MUL = "x";
    private static final String CB_DIV = "/";
    private static final String CB_EQ = "=";

    private static final MathContext DIV_MC = new MathContext(20, RoundingMode.HALF_UP);

    // Per-user state
    private final Map<String, CalcState> states = new HashMap<String, CalcState>();

    private static class CalcState {
        String display; // what is shown in output headline
        BigDecimal current; // number being entered
        String currentText; // raw text being entered (for dot handling)
        BigDecimal acc; // accumulator
        String op; // pending operator
        boolean entering; // user is entering a number
        boolean justEvaluated;

        CalcState() {
            reset();
        }

        void reset() {
            display = "0";
            current = null;
            currentText = "";
            acc = null;
            op = null;
            entering = false;
            justEvaluated = false;
        }
    }

    public static void main(String[] args) throws Exception {
        String TOKEN = "";
        Properties properties = new Properties();
        FileInputStream input = null;

        try {
            input = new FileInputStream("config.properties");
            properties.load(input);
            TOKEN = properties.getProperty("Token");
        } catch (IOException e) {
            e.printStackTrace();
        } finally {
            if (input != null) {
                try {
                    input.close();
                } catch (IOException e) {
                }
            }
        }

        NandboxClient client = NandboxClient.get();
        client.connect(TOKEN, new ExtensionCustomLogic());
    }

    @Override
    public void onConnect(Nandbox.Api api) {
        this.api = api;
    }

    @Override
    public void onMenuCallBack(MenuCallback menuCallback) {
        if (menuCallback == null) {
            return;
        }
        if (menuCallback.getUser() == null) {
            return;
        }
        List<MenuCallback.Cell> cells = menuCallback.getCells();
        if (cells == null || cells.isEmpty()) {
            return;
        }

        String userId = menuCallback.getUser().getId();
        String appId = menuCallback.getApp_id();
        String menuId = menuCallback.getMenu_id();
        if (userId == null || appId == null || menuId == null) {
            return;
        }

        MenuCallback.Cell triggered = findTriggeredCell(cells);
        if (triggered == null) {
            return;
        }

        String cb = triggered.getCallback();
        if (cb == null) {
            return;
        }

        CalcState st = getState(userId);

        boolean changed = applyCallback(st, cb);
        if (!changed) {
            return;
        }

        // Update ONLY the output cell
        JSONArray updatedCells = new JSONArray();
        JSONObject out = new JSONObject();
        out.put("callback", DISPLAY_CALLBACK);
        out.put("form", "output");
        out.put("headline", st.display);
        updatedCells.add(out);

        this.api.updateMenuCell(userId, menuId, appId, updatedCells, Utils.getUniqueId(), Boolean.FALSE);
    }

    private CalcState getState(String userId) {
        CalcState st = (CalcState) states.get(userId);
        if (st == null) {
            st = new CalcState();
            states.put(userId, st);
        }
        return st;
    }

    private MenuCallback.Cell findTriggeredCell(List<MenuCallback.Cell> cells) {
        // Prefer button forms; ignore the output cell if present.
        for (int i = 0; i < cells.size(); i++) {
            MenuCallback.Cell c = (MenuCallback.Cell) cells.get(i);
            if (c == null) {
                continue;
            }
            String form = c.getForm();
            if (form != null && "button".equals(form)) {
                return c;
            }
        }
        // Fallback: first cell
        return (MenuCallback.Cell) cells.get(0);
    }

    private boolean applyCallback(CalcState st, String cb) {
        if (isDigit(cb) || CB_DOT.equals(cb)) {
            if (st.justEvaluated) {
                // start new expression
                st.acc = null;
                st.op = null;
                st.current = null;
                st.currentText = "";
                st.entering = false;
                st.justEvaluated = false;
            }
            appendDigitOrDot(st, cb);
            st.display = st.currentText.length() == 0 ? "0" : st.currentText;
            return true;
        }

        if (CB_ADD.equals(cb) || CB_SUB.equals(cb) || CB_MUL.equals(cb) || CB_DIV.equals(cb)) {
            st.justEvaluated = false;
            return applyOperator(st, cb);
        }

        if (CB_EQ.equals(cb)) {
            return evaluate(st);
        }

        // Ignore unknown callbacks (including output callback)
        return false;
    }

    private void appendDigitOrDot(CalcState st, String cb) {
        if (!st.entering) {
            st.currentText = "";
            st.current = null;
            st.entering = true;
        }

        if (CB_DOT.equals(cb)) {
            if (st.currentText.indexOf('.') >= 0) {
                return;
            }
            if (st.currentText.length() == 0) {
                st.currentText = "0.";
            } else {
                st.currentText = st.currentText + ".";
            }
        } else {
            // digit
            if (st.currentText.length() == 1 && st.currentText.charAt(0) == '0' && st.currentText.indexOf('.') < 0) {
                st.currentText = cb;
            } else {
                st.currentText = st.currentText + cb;
            }
        }

        st.current = safeParseBigDecimal(st.currentText);
    }

    private boolean applyOperator(CalcState st, String op) {
        if (st.entering) {
            // commit current into accumulator with previous op
            BigDecimal n = st.current;
            if (n == null) {
                n = BigDecimal.ZERO;
            }
            if (st.acc == null) {
                st.acc = n;
            } else if (st.op != null) {
                BigDecimal res = compute(st.acc, n, st.op);
                if (res == null) {
                    st.reset();
                    st.display = "Error";
                    return true;
                }
                st.acc = res;
            }
            st.entering = false;
            st.currentText = "";
            st.current = null;
            st.display = format(st.acc);
        } else {
            // No current number; allow operator change if accumulator exists
            if (st.acc == null) {
                // treat as 0 <op>
                st.acc = BigDecimal.ZERO;
                st.display = "0";
            }
        }
        st.op = op;
        return true;
    }

    private boolean evaluate(CalcState st) {
        if (st.op == null) {
            // Nothing to evaluate; keep current display
            st.justEvaluated = true;
            if (st.entering) {
                st.display = st.currentText.length() == 0 ? "0" : st.currentText;
            } else if (st.acc != null) {
                st.display = format(st.acc);
            }
            return true;
        }

        BigDecimal rhs = null;
        if (st.entering) {
            rhs = st.current;
        }
        if (rhs == null) {
            // If user presses '=' without entering rhs, use accumulator as rhs (common calculator behavior)
            rhs = st.acc == null ? BigDecimal.ZERO : st.acc;
        }

        if (st.acc == null) {
            st.acc = BigDecimal.ZERO;
        }

        BigDecimal res = compute(st.acc, rhs, st.op);
        if (res == null) {
            st.reset();
            st.display = "Error";
            return true;
        }

        st.acc = res;
        st.display = format(res);
        st.op = null;
        st.entering = false;
        st.current = null;
        st.currentText = "";
        st.justEvaluated = true;
        return true;
    }

    private BigDecimal compute(BigDecimal a, BigDecimal b, String op) {
        if (a == null) {
            a = BigDecimal.ZERO;
        }
        if (b == null) {
            b = BigDecimal.ZERO;
        }
        if (CB_ADD.equals(op)) {
            return a.add(b);
        }
        if (CB_SUB.equals(op)) {
            return a.subtract(b);
        }
        if (CB_MUL.equals(op)) {
            return a.multiply(b);
        }
        if (CB_DIV.equals(op)) {
            if (b.compareTo(BigDecimal.ZERO) == 0) {
                return null;
            }
            return a.divide(b, DIV_MC);
        }
        return null;
    }

    private boolean isDigit(String cb) {
        if (cb == null || cb.length() != 1) {
            return false;
        }
        char ch = cb.charAt(0);
        return ch >= '0' && ch <= '9';
    }

    private BigDecimal safeParseBigDecimal(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim();
        if (t.length() == 0) {
            return null;
        }
        if (".".equals(t) || "-".equals(t) || "-.".equals(t)) {
            return null;
        }
        try {
            return new BigDecimal(t);
        } catch (Exception e) {
            return null;
        }
    }

    private String format(BigDecimal v) {
        if (v == null) {
            return "0";
        }
        // Strip trailing zeros for nicer display
        try {
            BigDecimal s = v.stripTrailingZeros();
            String p = s.toPlainString();
            if (p == null || p.length() == 0) {
                return "0";
            }
            return p;
        } catch (Exception e) {
            return v.toPlainString();
        }
    }
}
