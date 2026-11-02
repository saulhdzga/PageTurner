package dev.pageturner.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The app's visual language: one dark palette, a 4 dp geometry grid, a small
 * type scale, and the factories both screens are built from.
 *
 * <p>Everything is drawn with framework drawables. A themed Material button
 * would pull in Material Components, which this app deliberately does not
 * depend on, so shape, padding and the pressed/disabled states are assembled
 * here instead.
 *
 * <p>Colours are opaque ARGB ints rather than resources: they are used from
 * Java only, and keeping them next to the factories makes the two screens share
 * one source of truth.
 */
public final class Ui {

    private Ui() {
    }

    // ------------------------------------------------------------- palette

    public static final int BG = 0xFF0B0D12;
    public static final int SURFACE = 0xFF151922;
    public static final int RAISED = 0xFF1C2230;
    public static final int BORDER = 0xFF273043;
    public static final int TEXT = 0xFFE6EAF2;
    public static final int MUTED = 0xFF93A0B4;
    /** Warm amber. Reserved for the one primary action on a screen. */
    public static final int ACCENT = 0xFFE8A33D;
    public static final int ACCENT_PRESSED = 0xFFC98A2E;
    /** Text and glyphs that sit on {@link #ACCENT}. */
    public static final int ACCENT_INK = 0xFF1A1206;
    public static final int OK = 0xFF46B17B;
    /**
     * Informational state that is not a warning: a catalogue book that is not
     * on the device yet. Blue keeps it distinct from the amber "in progress"
     * state and from the green "read" one.
     */
    public static final int INFO = 0xFF6EA8DC;
    public static final int ERROR = 0xFFE05C5C;

    /** Secondary surfaces darken instead of brightening when held. */
    private static final int RAISED_PRESSED = 0xFF232B3B;

    /** 20% white: visible on every fill, never louder than the content. */
    private static final int RIPPLE = 0x33FFFFFF;

    // ------------------------------------------------------------ geometry

    public static final int PAD = 16;
    public static final int GAP = 12;
    public static final int SECTION = 24;

    private static final int RADIUS_BUTTON = 14;
    private static final int RADIUS_CARD = 18;
    /** A radius past half the height makes any rect a pill. */
    private static final int RADIUS_PILL = 999;

    private static final float DISPLAY_SP = 22f;
    private static final float TITLE_SP = 16f;
    private static final float BODY_SP = 16f;
    private static final float HERO_SP = 19f;
    private static final float LABEL_SP = 13f;
    private static final float MICRO_SP = 11f;
    private static final float BUTTON_SP = 15f;

    /** Converts the design's dp values to pixels. */
    public static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    // ---------------------------------------------------------------- type

    /** Screen title. One line only, so a long label truncates instead of wrapping. */
    public static TextView display(Context context, CharSequence text) {
        TextView view = type(context, text, DISPLAY_SP, TEXT, Typeface.DEFAULT_BOLD);
        view.setMaxLines(1);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setIncludeFontPadding(false);
        return view;
    }

    /** Book or section title. */
    public static TextView title(Context context, CharSequence text) {
        return type(context, text, TITLE_SP, TEXT, Typeface.DEFAULT_BOLD);
    }

    public static TextView body(Context context, CharSequence text) {
        TextView view = type(context, text, BODY_SP, TEXT, Typeface.DEFAULT);
        view.setLineSpacing(0f, 1.25f);
        return view;
    }

    /** The sentence being read: body size lifted, with room to breathe. */
    public static TextView hero(Context context, CharSequence text) {
        TextView view = type(context, text, HERO_SP, TEXT, Typeface.DEFAULT);
        view.setLineSpacing(0f, 1.35f);
        return view;
    }

    public static TextView label(Context context, CharSequence text) {
        return type(context, text, LABEL_SP, MUTED, Typeface.DEFAULT);
    }

    /**
     * Smallest step in the scale. The tracking is what stops 11 sp from
     * reading as a mistake rather than a caption.
     */
    public static TextView micro(Context context, CharSequence text) {
        TextView view = type(context, text, MICRO_SP, MUTED, Typeface.DEFAULT);
        view.setLetterSpacing(0.08f);
        view.setIncludeFontPadding(false);
        return view;
    }

    private static TextView type(Context context, CharSequence text, float sizeSp,
                                 int color, Typeface face) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(color);
        view.setTypeface(face);
        return view;
    }

    // ------------------------------------------------------------- buttons

    public static Button primaryButton(Context context, CharSequence text) {
        return button(context, text, ACCENT, ACCENT_PRESSED, ACCENT_INK, 0);
    }

    public static Button secondaryButton(Context context, CharSequence text) {
        return button(context, text, RAISED, RAISED_PRESSED, TEXT, BORDER);
    }

    /**
     * The same secondary surface for views that are buttons but are not
     * {@link Button}s (the two-line mode cell).
     */
    /** The accent fill as a plain drawable, for swapping a button's role. */
    public static Drawable primarySurface(Context context) {
        return stateful(context, ACCENT, ACCENT_PRESSED, RADIUS_BUTTON, 0);
    }

    public static Drawable secondarySurface(Context context) {
        return stateful(context, RAISED, RAISED_PRESSED, RADIUS_BUTTON, BORDER);
    }

    private static Button button(Context context, CharSequence text, int fill,
                                 int pressed, int ink, int stroke) {
        Button view = new Button(context);
        view.setAllCaps(false);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, BUTTON_SP);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setTextColor(inkStates(ink));
        view.setGravity(Gravity.CENTER);
        view.setIncludeFontPadding(false);
        view.setMinHeight(dp(context, 52));
        view.setPadding(dp(context, 12), dp(context, 10),
                dp(context, 12), dp(context, 10));
        // The platform button style animates elevation on press. A shadow under
        // a flat fill reads as a rendering bug, and the pressed fill already
        // gives the feedback.
        view.setStateListAnimator(null);
        view.setBackground(stateful(context, fill, pressed, RADIUS_BUTTON, stroke));
        return view;
    }

    /**
     * Text colour is independent of the background drawable, so the disabled
     * ink has to be expressed as its own state list or it would stay bright on
     * a 40% fill.
     */
    private static ColorStateList inkStates(int ink) {
        return new ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                // On the flat disabled fill the ink stays legible instead of
                // fading into it.
                new int[]{withAlpha(TEXT, 0.55f), ink});
    }

    /**
     * A rounded fill with disabled and pressed states, wrapped in a ripple.
     *
     * <p>A StateListDrawable (rather than a ripple alone) carries the disabled
     * state: a ripple has no concept of a 40% fill, and the difference between
     * an unavailable action and an available one has to be visible without
     * being touched. The ripple is kept for the touch feedback and carries a
     * rounded mask, because the state list itself has no outline and a null
     * mask would flood the corners with a rectangle.
     */
    private static Drawable stateful(Context context, int fill, int pressed,
                                     int radiusDp, int stroke) {
        // A dimmed accent turns muddy brown and reads as a rendering fault, not
        // as "unavailable". Disabled collapses to a flat raised surface instead,
        // which is unmistakably a different state rather than a worse colour.
        int disabledStroke = stroke == 0 ? 0 : withAlpha(stroke, 0.4f);
        int disabledFill = fill == ACCENT ? RAISED : withAlpha(fill, 0.4f);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled},
                shape(context, disabledFill, radiusDp, disabledStroke));
        states.addState(new int[]{android.R.attr.state_pressed},
                shape(context, pressed, radiusDp, stroke));
        states.addState(new int[]{}, shape(context, fill, radiusDp, stroke));

        Drawable mask = shape(context, 0xFFFFFFFF, radiusDp, 0);
        return new RippleDrawable(ColorStateList.valueOf(RIPPLE), states, mask);
    }

    private static GradientDrawable shape(Context context, int fill, int radiusDp,
                                          int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(context, radiusDp));
        if (stroke != 0) {
            drawable.setStroke(dp(context, 1), stroke);
        }
        return drawable;
    }

    // -------------------------------------------------------------- pieces

    /** Rounded SURFACE panel with a BORDER hairline. */
    public static LinearLayout card(Context context, int radiusDp) {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.VERTICAL);
        view.setBackground(cardBackground(context, radiusDp));
        return view;
    }

    /** Card background for views that cannot be a {@link LinearLayout}. */
    public static Drawable cardBackground(Context context, int radiusDp) {
        return shape(context, SURFACE, radiusDp, BORDER);
    }

    /** Card surface that reacts to touch, used for device rows. */
    public static Drawable tappableCard(Context context, int radiusDp) {
        return stateful(context, SURFACE, RAISED, radiusDp, BORDER);
    }

    /** Small raised chip, used for the device address. */
    public static TextView pill(Context context, CharSequence text) {
        TextView view = micro(context, text);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(context, 12), dp(context, 6),
                dp(context, 12), dp(context, 6));
        view.setBackground(shape(context, RAISED, RADIUS_PILL, BORDER));
        return view;
    }

    /**
     * The one text field: a filter over a list, on the same raised surface as
     * a secondary button.
     *
     * <p>Built here rather than on the library screen because the platform's
     * EditText background is a light underline that appears white on this dark
     * palette, which looks like an unstyled regression next to the buttons.
     */
    public static EditText textField(Context context, CharSequence hint) {
        EditText view = new EditText(context);
        view.setSingleLine(true);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, BODY_SP);
        view.setTextColor(TEXT);
        view.setHintTextColor(MUTED);
        view.setHint(hint);
        view.setIncludeFontPadding(false);
        view.setPadding(dp(context, 12), dp(context, 10),
                dp(context, 12), dp(context, 10));
        view.setBackground(shape(context, RAISED, RADIUS_BUTTON, BORDER));
        // The IME's own action key becomes "search"; the filter runs on every
        // keystroke, so the key only needs to dismiss the keyboard.
        view.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        return view;
    }

    /**
     * An 11 sp action for things that must not compete with playback.
     * The 48 dp minimum keeps the touch target accessible at that type size.
     */
    public static TextView textButton(Context context, CharSequence text) {
        TextView view = micro(context, text);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(context, 48));
        view.setMinWidth(dp(context, 48));
        view.setPadding(dp(context, 8), 0, dp(context, 8), 0);
        view.setClickable(true);
        view.setFocusable(true);
        GradientDrawable mask = shape(context, 0xFFFFFFFF, RADIUS_BUTTON, 0);
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, mask));
        return view;
    }

    /**
     * The swipe surface. A rounded panel rather than a flat block: the border
     * separates it from BG and the corners make it read as an instrument, not
     * an unfinished view.
     */
    /**
     * One surface that is both a pair of buttons and a gesture pad.
     *
     * <p>Tapping a half and swiping towards it do the same thing, so a
     * "buttons" mode and a "touch" mode were two names for one control. What is
     * worth choosing is the axis: horizontal suits landscape and page-like
     * gestures, vertical suits one-handed portrait reading.
     *
     * @param vertical true for prev-above/next-below, false for left/right
     */
    public static FrameLayout actionPad(
            Context context, boolean vertical, Runnable onPrev, Runnable onNext) {
        FrameLayout pad = new FrameLayout(context);
        pad.setBackground(shape(context, SURFACE, RADIUS_CARD, BORDER));

        LinearLayout halves = new LinearLayout(context);
        halves.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        halves.setGravity(Gravity.CENTER);

        // Vertical reads "forward is up", like pushing a page away: the top
        // half advances, which is also what a drag towards the top does.
        View prevHalf = half(context, vertical ? "\u2193" : "\u2190", "Prev");
        View nextHalf = half(context, vertical ? "\u2191" : "\u2192", "Next");
        View first = vertical ? nextHalf : prevHalf;
        View second = vertical ? prevHalf : nextHalf;

        // Weight distributes along the axis only: the cross axis needs an
        // explicit MATCH_PARENT or the half measures to zero and the pad paints
        // nothing but its divider.
        halves.addView(first, vertical
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        View divider = new View(context);
        divider.setBackgroundColor(BORDER);
        LinearLayout.LayoutParams dividerParams = vertical
                ? new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1))
                : new LinearLayout.LayoutParams(
                        dp(context, 1), ViewGroup.LayoutParams.MATCH_PARENT);
        if (vertical) {
            dividerParams.leftMargin = dp(context, 32);
            dividerParams.rightMargin = dp(context, 32);
        } else {
            dividerParams.topMargin = dp(context, 32);
            dividerParams.bottomMargin = dp(context, 32);
        }
        halves.addView(divider, dividerParams);

        halves.addView(second, vertical
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        pad.addView(halves, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final float[] downX = new float[1];
        final float[] downY = new float[1];
        final int threshold = dp(context, 56);
        final int tapSlop = dp(context, 16);

        pad.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX[0] = event.getX();
                    downY[0] = event.getY();
                    return true;
                case MotionEvent.ACTION_UP:
                    float dx = event.getX() - downX[0];
                    float dy = event.getY() - downY[0];
                    if (vertical && Math.abs(dy) > threshold && Math.abs(dy) > Math.abs(dx)) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        // Dragging up advances: forward is towards the top.
                        if (dy < 0) {
                            onNext.run();
                        } else {
                            onPrev.run();
                        }
                    } else if (!vertical && Math.abs(dx) > threshold && Math.abs(dx) > Math.abs(dy)) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        if (dx < 0) {
                            onNext.run();
                        } else {
                            onPrev.run();
                        }
                    } else if (Math.abs(dx) < tapSlop && Math.abs(dy) < tapSlop) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        // Forward is the top half when vertical (it carries the
                        // "next" label) and the right half when horizontal.
                        boolean forward = vertical
                                ? event.getY() < v.getHeight() / 2f
                                : event.getX() > v.getWidth() / 2f;
                        if (forward) {
                            onNext.run();
                        } else {
                            onPrev.run();
                        }
                    }
                    return true;
                default:
                    return true;
            }
        });

        return pad;
    }

    private static View half(Context context, String arrow, String caption) {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER);

        TextView glyph = new TextView(context);
        glyph.setText(arrow);
        glyph.setTextSize(TypedValue.COMPLEX_UNIT_SP, 44);
        glyph.setTextColor(TEXT);
        glyph.setGravity(Gravity.CENTER);
        glyph.setIncludeFontPadding(false);
        column.addView(glyph);

        TextView text = new TextView(context);
        text.setText(caption.toUpperCase());
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        text.setLetterSpacing(0.08f);
        text.setTextColor(MUTED);
        text.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        textParams.topMargin = dp(context, 6);
        column.addView(text, textParams);

        return column;
    }

    /** Decorative status dot. The caller sizes it through its layout params. */
    public static View dot(Context context, int color) {
        View view = new View(context);
        GradientDrawable oval = new GradientDrawable();
        oval.setShape(GradientDrawable.OVAL);
        oval.setColor(color);
        view.setBackground(oval);
        // It repeats the colour of the text next to it; a screen reader saying
        // "dot" would only add noise.
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    private static int withAlpha(int color, float alpha) {
        int a = Math.round(255f * alpha);
        return (color & 0x00FFFFFF) | (a << 24);
    }
}
