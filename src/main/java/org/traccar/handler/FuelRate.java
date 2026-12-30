/*
 * Copyright 2026 TelConHN
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.traccar.handler;

/**
 * Litros por hora de una unidad: lo que bajó el sensor entre las horas que trabajó.
 *
 * <p>Sirve para los usos cortos, que gastan menos de lo que el sensor puede marcar. Empieza con el consumo que puso
 * Telcon en la calibración, como si ya se hubieran medido {@link #BASE_HOURS} horas, y cada uso lo va corrigiendo.
 * Solo recuerda las últimas {@link #MEMORY_HOURS} horas de trabajo: con otra carga conectada el consumo es otro.
 *
 * <p>Las horas de usos cortos esperan a que el sensor baje un escalón para entrar en la cuenta junto con esos litros.
 * Si ya debió bajar dos y no bajó ninguno, entran con 0 litros: gasta menos de lo que se creía.
 */
public final class FuelRate {

    static final double BASE_HOURS = 2;
    static final double MEMORY_HOURS = 8;
    static final double MIN_HOURS = 1;
    static final double MIN_STEPS = 3;
    static final double LIMIT = 3;
    static final long GAP = 10 * 60_000L;
    /** El filtro cierra la cuenta de una marcha unos 40 minutos después de apagar. */
    static final long CLOSE = 60 * 60_000L;

    private double base;
    private double liters;
    private double hours;
    private double pendingLiters;
    private double pendingHours;
    private long lastOn;

    private long lastTime;
    private boolean lastIgnition;

    public FuelRate() {
    }

    /** Sigue desde lo guardado con {@link #state()}; time e ignition son los de esa posición. */
    public static FuelRate restore(String state, long time, boolean ignition) {
        FuelRate rate = new FuelRate();
        if (state != null) {
            try {
                String[] values = state.split(";");
                rate.base = Double.parseDouble(values[0]);
                rate.liters = Double.parseDouble(values[1]);
                rate.hours = Double.parseDouble(values[2]);
                rate.pendingLiters = Double.parseDouble(values[3]);
                rate.pendingHours = Double.parseDouble(values[4]);
                rate.lastOn = Long.parseLong(values[5]);
                rate.lastTime = time;
                rate.lastIgnition = ignition;
            } catch (RuntimeException e) {
                return new FuelRate();
            }
        }
        return rate;
    }

    public String state() {
        return base + ";" + round(liters) + ";" + round(hours) + ";" + round(pendingLiters) + ";"
                + round(pendingHours) + ";" + lastOn;
    }

    private static double round(double value) {
        return Math.round(value * 10000) / 10000.0;
    }

    /**
     * Una lectura más. base: litros por hora que puso Telcon (0 = nada); spent: lo que el filtro contó como gastado con
     * esta lectura; step: litros de un escalón del sensor.
     */
    public void add(long time, boolean ignition, double base, double spent, double step) {
        if (base != this.base) {
            this.base = base;
            liters = base * BASE_HOURS;
            hours = base > 0 ? BASE_HOURS : 0;
        }
        if (lastTime != 0 && time <= lastTime) {
            return;
        }
        if (lastTime != 0 && lastIgnition) {
            pendingHours += Math.min(GAP, time - lastTime) / 3_600_000.0;
            lastOn = time;
        }
        if (ignition) {
            lastOn = time;
        }
        lastTime = time;
        lastIgnition = ignition;
        pendingLiters += spent;
        if (time - lastOn < CLOSE) {
            return;
        }
        if (pendingLiters != 0 || step > 0 && current(step) * pendingHours >= 2 * step) {
            liters = Math.max(0, liters + pendingLiters);
            hours += pendingHours;
            pendingLiters = 0;
            pendingHours = 0;
            if (hours > MEMORY_HOURS) {
                liters *= MEMORY_HOURS / hours;
                hours = MEMORY_HOURS;
            }
        }
    }

    /** Si la corrección que hizo el filtro para ese uso ({@code run}) es de un consumo y no de una carga. */
    public boolean isUse(long run) {
        return lastOn != 0 && run <= lastOn + CLOSE;
    }

    /** Litros por hora, o 0 si todavía no se sabe. */
    public double current(double step) {
        if (hours <= 0 || base <= 0 && (hours < MIN_HOURS || liters < MIN_STEPS * step)) {
            return 0;
        }
        double value = liters / hours;
        return base > 0 ? Math.max(base / LIMIT, Math.min(base * LIMIT, value)) : value;
    }

}
