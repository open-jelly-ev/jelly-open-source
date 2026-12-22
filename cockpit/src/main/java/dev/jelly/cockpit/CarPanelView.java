package dev.jelly.cockpit;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * Painel nativo de telemetria: velocidade grande (km/h), marcha,
 * autonomia, bateria e odômetro — via CarProps (VHAL reflexivo).
 * Atualiza a cada ~1,5s enquanto anexado à janela.
 */
public final class CarPanelView extends LinearLayout {

    private final TextView speed;
    private final TextView gear;
    private final TextView range;
    private final TextView batt;
    private final TextView odo;

    private final Handler ticker = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            ticker.postDelayed(this, 1_500);
        }
    };

    public CarPanelView(Context ctx) {
        super(ctx);
        float d = ctx.getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER);
        setPadding((int) (16 * d), (int) 0, (int) (16 * d), (int) (8 * d));

        LinearLayout speedRow = new LinearLayout(ctx);
        speedRow.setOrientation(HORIZONTAL);
        speedRow.setGravity(Gravity.CENTER | Gravity.BOTTOM);
        speed = new TextView(ctx);
        speed.setTextSize(56f);
        speed.setTextColor(0xFFECEFF1);
        speed.setText("—");
        TextView unit = new TextView(ctx);
        unit.setText(" km/h");
        unit.setTextSize(16f);
        unit.setTextColor(0xFF78909C);
        unit.setPadding(0, 0, 0, (int) (10 * d));
        speedRow.addView(speed);
        speedRow.addView(unit);
        addView(speedRow);

        gear = new TextView(ctx);
        gear.setTextSize(20f);
        gear.setTextColor(0xFF102027);
        gear.setGravity(Gravity.CENTER);
        gear.setBackgroundColor(0xFF4DD0E1);
        gear.setText("—");
        LinearLayout.LayoutParams gearLp = new LinearLayout.LayoutParams(
                (int) (44 * d), (int) (36 * d));
        gearLp.topMargin = (int) (4 * d);
        addView(gear, gearLp);

        LinearLayout info = new LinearLayout(ctx);
        info.setOrientation(HORIZONTAL);
        info.setGravity(Gravity.CENTER);
        info.setPadding(0, (int) (12 * d), 0, 0);
        range = infoText(ctx);
        batt = infoText(ctx);
        info.addView(range);
        info.addView(batt);
        addView(info);

        odo = new TextView(ctx);
        odo.setTextSize(11f);
        odo.setTextColor(0xFF546E7A);
        odo.setGravity(Gravity.CENTER);
        odo.setPadding(0, (int) (8 * d), 0, 0);
        addView(odo);
    }

    private TextView infoText(Context ctx) {
        TextView tv = new TextView(ctx);
        tv.setTextSize(13f);
        tv.setTextColor(0xFFB0BEC5);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding((int) (12 * ctx.getResources().getDisplayMetrics().density),
                0, (int) (12 * ctx.getResources().getDisplayMetrics().density), 0);
        tv.setText("—");
        return tv;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        CarProps.connectAsync(getContext().getApplicationContext());
        ticker.post(tick);
    }

    @Override
    protected void onDetachedFromWindow() {
        ticker.removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    private void refresh() {
        float kmh = CarProps.speedKmh();
        speed.setText(Float.isNaN(kmh) ? "—"
                : String.format(Locale.US, "%.0f", kmh));
        gear.setText(CarProps.gearText());

        float rangeM = CarProps.getFloat(CarProps.RANGE_REMAINING, Float.NaN);
        if (!Float.isNaN(rangeM)) {
            range.setText(String.format(Locale.US, "%.0f km", rangeM / 1000f));
        } else {
            int fuelMl = CarProps.getInt(CarProps.FUEL_LEVEL, -1);
            range.setText(fuelMl >= 0
                    ? String.format(Locale.US, "%.1f L", fuelMl / 1000f)
                    : "—");
        }

        float battWh = CarProps.getFloat(CarProps.EV_BATTERY_LEVEL, Float.NaN);
        batt.setText(!Float.isNaN(battWh)
                ? String.format(Locale.US, "%.1f kWh", battWh / 1000f)
                : "—");

        float odoKm = CarProps.getFloat(CarProps.PERF_ODOMETER, Float.NaN);
        odo.setText(Float.isNaN(odoKm) ? ""
                : String.format(Locale.US, "odo %,.0f km", odoKm));
    }
}
