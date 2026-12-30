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
package org.traccar.reports.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

// Un día de combustible de una unidad (informe Combustible). Litros; un día = medianoche a medianoche en la zona
// horaria del usuario. Los días sin reportes con combustible no traen fila.
public class FuelReportItem {

    // Un tramo encendido. open: seguía encendido en el último reporte del periodo.
    public static class Segment {
        private Date start;
        private Date end;
        private boolean open;

        public Segment() {
        }

        public Segment(Date start, Date end, boolean open) {
            this.start = start;
            this.end = end;
            this.open = open;
        }

        public Date getStart() {
            return start;
        }

        public Date getEnd() {
            return end;
        }

        public boolean getOpen() {
            return open;
        }
    }

    // Una carga o una pérdida (de los eventos deviceFuelIncrease / deviceFuelDrop).
    public static class Change {
        private Date time;
        private double before;
        private double after;

        public Change() {
        }

        public Change(Date time, double before, double after) {
            this.time = time;
            this.before = before;
            this.after = after;
        }

        public Date getTime() {
            return time;
        }

        public double getBefore() {
            return before;
        }

        public double getAfter() {
            return after;
        }
    }

    private long deviceId;
    private String deviceName;
    private Date day;
    private Date startTime;
    private Date endTime;
    private double startFuel;
    private double endFuel;
    private double capacity;
    private double loaded;
    private double lost;
    private double spent;
    private double used;
    private boolean estimated;
    private double rate;
    private double rateLiters;
    private double rateHours;
    private double adjusted;
    private double step;
    private boolean refined;
    private Date settledRun;
    private boolean ignitionKnown;
    private long engineTime; // milisegundos
    private List<Segment> segments = new ArrayList<>();
    private List<Change> loads = new ArrayList<>();
    private List<Change> drops = new ArrayList<>();

    public long getDeviceId() {
        return deviceId;
    }

    public void setDeviceId(long deviceId) {
        this.deviceId = deviceId;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public void setDeviceName(String deviceName) {
        this.deviceName = deviceName;
    }

    public Date getDay() {
        return day;
    }

    public void setDay(Date day) {
        this.day = day;
    }

    public Date getStartTime() {
        return startTime;
    }

    public void setStartTime(Date startTime) {
        this.startTime = startTime;
    }

    public Date getEndTime() {
        return endTime;
    }

    public void setEndTime(Date endTime) {
        this.endTime = endTime;
    }

    public double getStartFuel() {
        return startFuel;
    }

    public void setStartFuel(double startFuel) {
        this.startFuel = startFuel;
    }

    public double getEndFuel() {
        return endFuel;
    }

    public void setEndFuel(double endFuel) {
        this.endFuel = endFuel;
    }

    // 0 si no se pudo saber (ningún reporte trajo fuel y fuelLevel a la vez).
    public double getCapacity() {
        return capacity;
    }

    public void setCapacity(double capacity) {
        this.capacity = capacity;
    }

    public double getLoaded() {
        return loaded;
    }

    public void setLoaded(double loaded) {
        this.loaded = loaded;
    }

    public double getLost() {
        return lost;
    }

    public void setLost(double lost) {
        this.lost = lost;
    }

    public double getSpent() {
        return spent;
    }

    public void setSpent(double spent) {
        this.spent = spent;
    }

    // Lo que ve el cliente: «spent» si el sensor lo pudo medir; si fue un uso corto, horas trabajadas por consumo por
    // hora, y lo que el sensor baje después se le descuenta (FuelReportProvider.estimate).
    public double getUsed() {
        return used;
    }

    public void setUsed(double used) {
        this.used = used;
    }

    // «used» se calculó con las horas trabajadas; no lo midió el sensor.
    public boolean getEstimated() {
        return estimated;
    }

    public void setEstimated(boolean estimated) {
        this.estimated = estimated;
    }

    // Cómo se calculó un uso corto; solo le llega a los administradores (hideCalculation). Litros por hora que valían
    // ese día, o 0 si no se saben.
    public double getRate() {
        return rate;
    }

    public void setRate(double rate) {
        this.rate = rate;
    }

    // De qué salió «rate»: litros que midió el sensor en los usos anteriores, y sus horas. 0 si lo llevaba Traccar.
    public double getRateLiters() {
        return rateLiters;
    }

    public void setRateLiters(double rateLiters) {
        this.rateLiters = rateLiters;
    }

    public double getRateHours() {
        return rateHours;
    }

    public void setRateHours(double rateHours) {
        this.rateHours = rateHours;
    }

    public void hideCalculation() {
        rate = 0;
        rateLiters = 0;
        rateHours = 0;
    }

    // Lo que se movió la lectura sin que fuera carga, gasto ni pérdida (el sistema la corrigió o se recalibró).
    // Con esto la cuenta siempre cierra: inicio + cargado - gastado - perdido + ajuste = final.
    public double getAdjusted() {
        return adjusted;
    }

    public void setAdjusted(double adjusted) {
        this.adjusted = adjusted;
    }

    // Litros que vale un escalón del sensor: lo más fino que se puede medir. 0 si no se sabe.
    public double getStep() {
        return step;
    }

    public void setStep(double step) {
        this.step = step;
    }

    // Interno: la hora del consumo que el ajuste de este día vino a completar, o null si no se sabe.
    @JsonIgnore
    public Date getSettledRun() {
        return settledRun;
    }

    public void setSettledRun(Date settledRun) {
        this.settledRun = settledRun;
    }

    // El gasto o la carga de este día se afinó con lo que marcó el sensor los días siguientes, ya estable.
    public boolean getRefined() {
        return refined;
    }

    public void setRefined(boolean refined) {
        this.refined = refined;
    }

    // false: ningún reporte del día trajo ignición; las horas y los tramos no dicen nada.
    public boolean getIgnitionKnown() {
        return ignitionKnown;
    }

    public void setIgnitionKnown(boolean ignitionKnown) {
        this.ignitionKnown = ignitionKnown;
    }

    public long getEngineTime() {
        return engineTime;
    }

    public void setEngineTime(long engineTime) {
        this.engineTime = engineTime;
    }

    public List<Segment> getSegments() {
        return segments;
    }

    public List<Change> getLoads() {
        return loads;
    }

    public List<Change> getDrops() {
        return drops;
    }

}
