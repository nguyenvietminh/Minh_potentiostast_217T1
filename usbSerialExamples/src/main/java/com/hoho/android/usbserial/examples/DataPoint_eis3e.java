package com.hoho.android.usbserial.examples;

import com.github.mikephil.charting.data.Entry;

public class DataPoint_eis3e {
    private float frequency;
    private float real;
    private float imag;
    private float magnitude;
    private float phase;

    public DataPoint_eis3e(float frequency, float real, float imag, float magnitude, float phase) {
        this.frequency = frequency;
        this.real = real;
        this.imag = imag;
        this.magnitude = magnitude;
        this.phase = phase;
    }

    public float getFrequency() {
        return frequency;
    }

    public float getReal() {
        return real;
    }

    public float getImag() {
        return imag; // Trả về giá trị âm để nyquist (standard: -Z'')
    }

    public float getMagnitude() {
        return magnitude;
    }

    public float getPhase() {
        return phase;
    }

    // Convert to Entry for Nyquist plot (real, -imag cho standard EIS)
    public Entry toNyquistEntry() {
        return new Entry(real, imag);
    }

    // Convert to Entry for Bode magnitude plot (frequency, magnitude in dB)
    public Entry toBodeMagnitudeEntry() {
        return new Entry(frequency, magnitude);
    }

    // Convert to Entry for Bode phase plot (frequency, phase)
    public Entry toBodePhaseEntry() {
        return new Entry(frequency, phase);
    }
}