package com.hoho.android.usbserial.examples;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.RadioGroup;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.github.mikephil.charting.charts.LineChart;
import com.github.mikephil.charting.components.AxisBase;
import com.github.mikephil.charting.components.XAxis;
import com.github.mikephil.charting.components.YAxis;
import com.github.mikephil.charting.data.Entry;
import com.github.mikephil.charting.data.LineData;
import com.github.mikephil.charting.data.LineDataSet;
import com.github.mikephil.charting.formatter.ValueFormatter;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class EIS3E extends Fragment {

    private enum UsbPermission { Unknown, Requested, Granted, Denied }

    private static final String INTENT_ACTION_GRANT_USB = BuildConfig.APPLICATION_ID + ".GRANT_USB";
    private static final int WRITE_WAIT_MILLIS = 2000;
    private static final int READ_WAIT_MILLIS = 1000;
    private static final int MAX_ENTRIES = 1000;
    private static final int MAX_BUFFER_SIZE = 1024 * 1024;
    private static final String TAG = "TerminalFragment";

    private int deviceId, portNum, baudRate;
    private int currentIndex = 0;
    private CompletableFuture<Void> sendFuture = null;
    private List<DataPoint_eis3e> rawEntries = Collections.synchronizedList(new ArrayList<>());
    private List<DataPoint_eis3e> entries = Collections.synchronizedList(new ArrayList<>());
    private final BroadcastReceiver broadcastReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (INTENT_ACTION_GRANT_USB.equals(intent.getAction())) {
                usbPermission = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        ? UsbPermission.Granted : UsbPermission.Denied;
                connect();
            }
        }
    };
    private final Handler mainLooper = new Handler(Looper.getMainLooper());
    private final ExecutorService executorService = Executors.newFixedThreadPool(2);
    private LineChart chart;
    private LineDataSet dataSet;
    private LineDataSet phaseDataSet; // For Bode phase plot
    private StringBuilder dataBuffer = new StringBuilder(1024);
    private UsbSerialPort usbSerialPort;
    private UsbPermission usbPermission = UsbPermission.Unknown;
    private boolean connected = false;
    private long lastChartUpdate = 0;
    private static final long CHART_UPDATE_INTERVAL = 100; // 100ms
    private boolean isReading = false;
    private boolean isNyquistPlot = true; // Default to Nyquist plot

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setHasOptionsMenu(true);
        setRetainInstance(true);
        deviceId = getArguments().getInt("device");
        portNum = getArguments().getInt("port");
        baudRate = getArguments().getInt("baud");
        synchronized (rawEntries) {
            rawEntries.clear();
        }
        synchronized (entries) {
            entries.clear();
        }
        currentIndex = 0;
        dataBuffer.setLength(0);
        Log.d(TAG, "Cleared rawEntries, entries, and dataBuffer on create");
    }

    @Override
    public void onStart() {
        super.onStart();
        if (getActivity() != null) {
            ContextCompat.registerReceiver(getActivity(), broadcastReceiver,
                    new IntentFilter(INTENT_ACTION_GRANT_USB), ContextCompat.RECEIVER_NOT_EXPORTED);
        }
    }

    @Override
    public void onStop() {
        if (getActivity() != null) {
            getActivity().unregisterReceiver(broadcastReceiver);
        }
        super.onStop();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!connected && (usbPermission == UsbPermission.Unknown || usbPermission == UsbPermission.Granted)) {
            mainLooper.post(this::connect);
        }
    }

    @Override
    public void onPause() {
        if (connected) {
            Log.d(TAG, "Disconnected");
            disconnect();
        }
        super.onPause();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (!executorService.isShutdown()) {
            executorService.shutdownNow();
        }
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.eis3e, container, false);
        chart = view.findViewById(R.id.chart);
        if (chart == null) {
            Log.e(TAG, "UI elements missing: chart=" + (chart == null));
            return view;
        }
        setupChart();

        // Initialize input fields
        EditText startFreq = view.findViewById(R.id.start_freq);
        EditText endFreq = view.findViewById(R.id.end_freq);
        EditText numPoints = view.findViewById(R.id.num_points);
        EditText numScans = view.findViewById(R.id.num_scans);
        RadioGroup freqModeGroup = view.findViewById(R.id.freq_mode_group);
        Button sendBtn = view.findViewById(R.id.send_btn);
        RadioGroup plotTypeGroup = view.findViewById(R.id.plot_type_group);

        sendBtn.setOnClickListener(v -> {
            String command = formatCommand(startFreq, endFreq, numPoints, numScans, freqModeGroup);
            if (command != null) {
                send(command);
            }
        });

        // Setup plot type switcher
        plotTypeGroup.setOnCheckedChangeListener((group, checkedId) -> {
            isNyquistPlot = checkedId == R.id.nyquist_mode;
            setupChart();
            updateChart();
            Log.d(TAG, "Switched to " + (isNyquistPlot ? "Nyquist" : "Bode") + " plot");
        });

        return view;
    }

    private String formatCommand(EditText startFreq, EditText endFreq, EditText numPoints, EditText numScans, RadioGroup freqModeGroup) {
        try {
            String mode = "3";
            String startFreqStr = startFreq.getText().toString().trim();
            if (startFreqStr.isEmpty()) {
                Toast.makeText(getActivity(), "Start frequency is required", Toast.LENGTH_SHORT).show();
                return null;
            }
            float startFreqValue = Float.parseFloat(startFreqStr);
            if (startFreqValue <= 0) {
                Toast.makeText(getActivity(), "Start frequency must be positive", Toast.LENGTH_SHORT).show();
                return null;
            }

            String endFreqStr = endFreq.getText().toString().trim();
            if (endFreqStr.isEmpty()) {
                Toast.makeText(getActivity(), "End frequency is required", Toast.LENGTH_SHORT).show();
                return null;
            }
            float endFreqValue = Float.parseFloat(endFreqStr);
            if (endFreqValue <= startFreqValue) {
                Toast.makeText(getActivity(), "End frequency must be greater than start frequency", Toast.LENGTH_SHORT).show();
                return null;
            }

            String numPointsStr = numPoints.getText().toString().trim();
            if (numPointsStr.isEmpty()) {
                Toast.makeText(getActivity(), "Number of points is required", Toast.LENGTH_SHORT).show();
                return null;
            }
            int numPointsValue = Integer.parseInt(numPointsStr);
            if (numPointsValue <= 0) {
                Toast.makeText(getActivity(), "Number of points must be positive", Toast.LENGTH_SHORT).show();
                return null;
            }

            String numScansStr = numScans.getText().toString().trim();
            if (numScansStr.isEmpty()) {
                Toast.makeText(getActivity(), "Number of scans is required", Toast.LENGTH_SHORT).show();
                return null;
            }
            int numScansValue = Integer.parseInt(numScansStr);
            if (numScansValue <= 0) {
                Toast.makeText(getActivity(), "Number of scans must be positive", Toast.LENGTH_SHORT).show();
                return null;
            }

            int freqMode = freqModeGroup.getCheckedRadioButtonId() == R.id.log_mode ? 0 : 1;
            String command = String.format(Locale.US, "%s#%.2f?%.2f/%d|%d$%d!",
                    mode, startFreqValue, endFreqValue, numPointsValue, numScansValue, freqMode);
            Log.d(TAG, "Formatted command: " + command);
            return command;
        } catch (NumberFormatException e) {
            Toast.makeText(getActivity(), "Invalid input format", Toast.LENGTH_SHORT).show();
            Log.e(TAG, "Error formatting command: " + e.getMessage());
            return null;
        }
    }

    private void setupChart() {
        chart.clear();
        chart.getDescription().setEnabled(true);
        chart.setTouchEnabled(true);
        chart.setDragEnabled(true);
        chart.setScaleEnabled(true);
        chart.setPinchZoom(true);

        XAxis xAxis = chart.getXAxis();
        xAxis.setPosition(XAxis.XAxisPosition.BOTTOM);
        xAxis.setDrawGridLines(true);
        xAxis.setLabelCount(5, true);

        YAxis leftAxis = chart.getAxisLeft();
        leftAxis.setDrawGridLines(true);
        leftAxis.setLabelCount(5, true);
        chart.getAxisRight().setEnabled(false);

        if (isNyquistPlot) {
            chart.getDescription().setText("Nyquist Plot (Z' vs Z'')");
            xAxis.setValueFormatter(new ValueFormatter() {
                @Override
                public String getAxisLabel(float value, AxisBase axis) {
                    return String.format("%.1f Ω", value);
                }
            });
            leftAxis.setValueFormatter(new ValueFormatter() {
                @Override
                public String getAxisLabel(float value, AxisBase axis) {
                    return String.format("%.1f Ω", value);
                }
            });
            dataSet = new LineDataSet(new ArrayList<>(), "Nyquist Data (Z', Z'')");
            dataSet.setDrawCircles(true);
            dataSet.setCircleRadius(3f);
            dataSet.setColor(Color.RED);
            dataSet.setCircleColor(Color.RED);
            dataSet.setDrawValues(false);
            dataSet.setMode(LineDataSet.Mode.LINEAR);
            chart.setData(new LineData(dataSet));
        } else {
            chart.getDescription().setText("Bode Plot");
            xAxis.setValueFormatter(new ValueFormatter() {
                @Override
                public String getAxisLabel(float value, AxisBase axis) {
                    return String.format("%.0f Hz", value);
                }
            });
            leftAxis.setValueFormatter(new ValueFormatter() {
                @Override
                public String getAxisLabel(float value, AxisBase axis) {
                    return String.format("%.1f dB", value);
                }
            });
            YAxis rightAxis = chart.getAxisRight();
            rightAxis.setEnabled(true);
            rightAxis.setDrawGridLines(true);
            rightAxis.setLabelCount(5, true);
            rightAxis.setValueFormatter(new ValueFormatter() {
                @Override
                public String getAxisLabel(float value, AxisBase axis) {
                    return String.format("%.0f °", value);
                }
            });

            dataSet = new LineDataSet(new ArrayList<>(), "Magnitude (dB)");
            dataSet.setColor(Color.BLUE);
            dataSet.setDrawCircles(true);
            dataSet.setCircleRadius(3f);
            dataSet.setCircleColor(Color.BLUE);
            dataSet.setDrawValues(false);
            dataSet.setMode(LineDataSet.Mode.LINEAR);
            dataSet.setAxisDependency(YAxis.AxisDependency.LEFT);

            phaseDataSet = new LineDataSet(new ArrayList<>(), "Phase (°)");
            phaseDataSet.setColor(Color.RED);
            phaseDataSet.setDrawCircles(true);
            phaseDataSet.setCircleRadius(3f);
            phaseDataSet.setCircleColor(Color.RED);
            phaseDataSet.setDrawValues(false);
            phaseDataSet.setMode(LineDataSet.Mode.LINEAR);
            phaseDataSet.setAxisDependency(YAxis.AxisDependency.RIGHT);

            LineData lineData = new LineData(dataSet, phaseDataSet);
            chart.setData(lineData);
        }

        chart.invalidate();
    }

    @Override
    public void onCreateOptionsMenu(@NonNull Menu menu, MenuInflater inflater) {
        inflater.inflate(R.menu.menu_terminal, menu);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.clear) {
            if (isUiAvailable()) {
                synchronized (rawEntries) {
                    rawEntries.clear();
                }
                synchronized (entries) {
                    entries.clear();
                }
                dataBuffer.setLength(0);
                currentIndex = 0;
                Log.d(TAG, "Cleared rawEntries, entries, dataBuffer, and reset currentIndex");
                updateChart();
            }
            return true;
        } else if (id == R.id.send_break) {
            if (!connected || usbSerialPort == null) {
                if (isUiAvailable()) {
                    mainLooper.post(() -> Toast.makeText(getActivity(), "Not connected", Toast.LENGTH_SHORT).show());
                }
            } else {
                try {
                    usbSerialPort.setBreak(true);
                    Thread.sleep(100);
                    usbSerialPort.setBreak(false);
                    Log.d(TAG, "Send <break>");
                } catch (Exception e) {
                    if (isUiAvailable()) {
                        mainLooper.post(() -> Toast.makeText(getActivity(), "BREAK failed: " + e.getMessage(), Toast.LENGTH_SHORT).show());
                    }
                }
            }
            return true;
        } else if (id == R.id.export_csv) {
            if (isUiAvailable()) {
                exportToCsv();
            }
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void exportToCsv() {
        if (!isUiAvailable()) {
            Log.e(TAG, "Cannot export CSV: UI not available");
            return;
        }

        synchronized (entries) {
            if (entries.isEmpty()) {
                mainLooper.post(() -> Toast.makeText(getActivity(), "No data to export", Toast.LENGTH_SHORT).show());
                Log.d(TAG, "Export CSV failed: entries is empty");
                return;
            }
        }

        try {
            String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String fileName = (isNyquistPlot ? "NyquistData_" : "BodeData_") + timestamp + ".csv";
            File directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File file = new File(directory, fileName);

            try (FileOutputStream fos = new FileOutputStream(file)) {
                String header = "Frequency,Real,Imag,Magnitude(dB),Phase\n";
                fos.write(header.getBytes());

                synchronized (entries) {
                    for (DataPoint_eis3e point : entries) {
                        String line = String.format(Locale.US, "%.2f,%.2f,%.2f,%.2f,%.2f\n",
                                point.getFrequency(), point.getReal(), point.getImag(),
                                point.getMagnitude(), point.getPhase());
                        fos.write(line.getBytes());
                    }
                }

                String filePath = file.getAbsolutePath();
                mainLooper.post(() -> Toast.makeText(getActivity(), "Exported to " + filePath, Toast.LENGTH_LONG).show());
                Log.d(TAG, "Exported CSV to: " + filePath);
            }
        } catch (IOException e) {
            mainLooper.post(() -> Toast.makeText(getActivity(), "Export failed: " + e.getMessage(), Toast.LENGTH_SHORT).show());
            Log.e(TAG, "Export CSV error: " + e.getMessage(), e);
        }
    }

    private void connect() {
        if (getActivity() == null) {
            Log.e(TAG, "Activity is null, cannot connect");
            return;
        }
        UsbManager usbManager = (UsbManager) getActivity().getSystemService(Context.USB_SERVICE);
        if (usbManager == null) {
            Log.d(TAG, "Connection failed: UsbManager unavailable");
            return;
        }
        UsbDevice device = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            device = usbManager.getDeviceList().values().stream()
                    .filter(v -> v.getDeviceId() == deviceId)
                    .findFirst().orElse(null);
        }
        if (device == null) {
            Log.d(TAG, "Connection failed: Device not found");
            return;
        }
        UsbSerialDriver driver = UsbSerialProber.getDefaultProber().probeDevice(device);
        if (driver == null) driver = CustomProber.getCustomProber().probeDevice(device);
        if (driver == null) {
            Log.d(TAG, "Connection failed: No driver for device");
            return;
        }
        if (portNum >= driver.getPorts().size()) {
            Log.d(TAG, "Connection failed: Not enough ports");
            return;
        }
        usbSerialPort = driver.getPorts().get(portNum);
        UsbDeviceConnection usbConnection = usbManager.openDevice(driver.getDevice());
        if (usbConnection == null && usbPermission == UsbPermission.Unknown && !usbManager.hasPermission(driver.getDevice())) {
            usbPermission = UsbPermission.Requested;
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_MUTABLE : 0;
            Intent intent = new Intent(INTENT_ACTION_GRANT_USB).setPackage(getActivity().getPackageName());
            PendingIntent usbPermissionIntent = PendingIntent.getBroadcast(getActivity(), 0, intent, flags);
            usbManager.requestPermission(driver.getDevice(), usbPermissionIntent);
            return;
        }
        if (usbConnection == null) {
            Log.d(TAG, "Connection failed: " + (usbManager.hasPermission(driver.getDevice()) ? "Open failed" : "Permission denied"));
            return;
        }
        try {
            usbSerialPort.open(usbConnection);
            usbSerialPort.setParameters(baudRate, 8, 1, UsbSerialPort.PARITY_NONE);
            Log.d(TAG, "Connected");
            connected = true;
            startReading();
        } catch (Exception e) {
            Log.d(TAG, "Connection failed: " + e.getMessage());
            disconnect();
        }
    }

    private void disconnect() {
        connected = false;
        isReading = false;
        try {
            if (usbSerialPort != null && usbSerialPort.isOpen()) {
                usbSerialPort.close();
            }
        } catch (IOException ignored) {}
        usbSerialPort = null;
    }

    private void send(String str) {
        if (!connected || usbSerialPort == null || getActivity() == null) {
            if (isUiAvailable()) {
                mainLooper.post(() -> Toast.makeText(getActivity(), "Not connected to device", Toast.LENGTH_SHORT).show());
            }
            return;
        }
        if (str == null || str.trim().isEmpty()) {
            if (isUiAvailable()) {
                mainLooper.post(() -> Toast.makeText(getActivity(), "Invalid or empty command", Toast.LENGTH_SHORT).show());
            }
            Log.d(TAG, "Send failed: Empty or null command");
            return;
        }
        sendFuture = CompletableFuture.runAsync(() -> {
            int retries = 3;
            while (retries > 0) {
                try {
                    Log.d(TAG, "Sending data: " + str);
                    byte[] data = str.getBytes();
                    usbSerialPort.write(data, WRITE_WAIT_MILLIS);
                    Log.d(TAG, "Data sent successfully");
                    return;
                } catch (Exception e) {
                    retries--;
                    Log.e(TAG, "Send error, retries left: " + retries + ", error: " + e.getMessage());
                    if (retries == 0 && isUiAvailable()) {
                        mainLooper.post(() -> Toast.makeText(getActivity(), "Send failed: " + e.getMessage(), Toast.LENGTH_SHORT).show());
                    }
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ignored) {}
                }
            }
        }, executorService);
    }

    private void read() {
        if (!connected || usbSerialPort == null || getActivity() == null) {
            if (isUiAvailable()) {
                mainLooper.post(() -> Toast.makeText(getActivity(), "Not connected or USB port not initialized", Toast.LENGTH_SHORT).show());
            }
            return;
        }
        try {
            byte[] buffer = new byte[1024];
            int len = usbSerialPort.read(buffer, READ_WAIT_MILLIS);
            receive(buffer, len);
        } catch (IOException e) {
            if (isUiAvailable()) {
                mainLooper.post(() -> {
                    Log.d(TAG, "Connection lost: " + e.getMessage());
                    disconnect();
                });
            }
        }
    }

    private void startReading() {
        if (isReading) return;
        isReading = true;
        executorService.execute(() -> {
            while (isReading && connected && usbSerialPort != null) {
                read();
            }
        });
    }

    private void receive(byte[] data, int len) {
        if (data.length == 0 || len == 0 || !isUiAvailable()) return;
        String receivedText = new String(data, 0, len).replaceAll("[^\\x20-\\x7E\\n;]", "");
        if (receivedText.isEmpty()) return;

        if (dataBuffer.length() > MAX_BUFFER_SIZE) {
            dataBuffer.delete(0, dataBuffer.length() - 512);
            Log.d(TAG, "Data buffer truncated to prevent overflow");
        }
        dataBuffer.append(receivedText);
        String bufferContent = dataBuffer.toString();
        int lastNewline = bufferContent.lastIndexOf('\n');
        if (lastNewline == -1) return;

        String completeData = bufferContent.substring(0, lastNewline);
        dataBuffer.delete(0, lastNewline + 1);

        for (String line : completeData.split("\n")) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.equals("a")) {
                Log.d(TAG, "Received echo: " + line);
                if (sendFuture != null) {
                    sendFuture.thenRun(this::updateChart);
                    sendFuture = null;
                }
                continue;
            }
            if (!line.matches("-?\\d+\\.\\d{2,};-?\\d+\\.\\d{2,};-?\\d+\\.\\d{2,}")) {
                Log.d(TAG, "Invalid data format: " + line);
                continue;
            }
            try {
                String[] parts = line.split(";");
                if (parts.length != 3) {
                    Log.d(TAG, "Invalid data parts: " + line);
                    continue;
                }
                float frequency = Float.parseFloat(parts[0].trim());
                float impedance = Float.parseFloat(parts[1].trim());
                float phase = Float.parseFloat(parts[2].trim());

                float real = (float) (impedance * Math.cos(Math.toRadians(phase)) * 1.07);
                float imag = (float) (impedance * Math.sin(Math.toRadians(phase)));
                float magnitude = (float) (20 * Math.log10(Math.sqrt(real * real + imag * imag)));

                synchronized (rawEntries) {
                    if (rawEntries.size() >= MAX_ENTRIES) rawEntries.remove(0);
                    rawEntries.add(new DataPoint_eis3e(frequency, real, imag, magnitude, phase));
                }

                synchronized (rawEntries) {
                    if (rawEntries.size() >= 3) {
                        int size = rawEntries.size();
                        DataPoint_eis3e prev = rawEntries.get(size - 3);
                        DataPoint_eis3e curr = rawEntries.get(size - 2);
                        DataPoint_eis3e next = rawEntries.get(size - 1);

                        float filteredReal = (prev.getReal() + curr.getReal() + next.getReal()) / 3.0f;
                        float filteredImag = (prev.getImag() + curr.getImag() + next.getImag()) / 3.0f;
                        float filteredFrequency = next.getFrequency(); // Use latest frequency
                        float filteredMagnitude = (float) (20 * Math.log10(Math.sqrt(filteredReal * filteredReal + filteredImag * filteredImag)));
                        float filteredPhase = next.getPhase(); // Use latest phase

                        synchronized (entries) {
                            if (entries.size() >= MAX_ENTRIES) entries.remove(0);
                            entries.add(new DataPoint_eis3e(filteredFrequency, filteredReal, filteredImag, filteredMagnitude, filteredPhase));
                            currentIndex++;
                        }

                        mainLooper.post(this::updateChart);
                    }
                }

                if (currentIndex >= 100) Log.d(TAG, "Received 100 points");
            } catch (NumberFormatException e) {
                Log.d(TAG, "Data parse error: " + line);
            } catch (Exception e) {
                Log.d(TAG, "Unexpected error: " + e.getMessage());
            }
        }
    }

    private void updateChart() {
        if (!isUiAvailable()) return;
        long currentTime = System.currentTimeMillis();
        if (currentTime - lastChartUpdate < CHART_UPDATE_INTERVAL) return;
        lastChartUpdate = currentTime;

        mainLooper.post(() -> {
            try {
                List<DataPoint_eis3e> entriesCopy;
                synchronized (entries) {
                    entriesCopy = new ArrayList<>(entries);
                }

                if (entriesCopy.isEmpty()) {
                    Log.d(TAG, "No data to plot, resetting chart to default range");
                    if (isNyquistPlot) {
                        chart.getXAxis().setAxisMinimum(-1f);
                        chart.getXAxis().setAxisMaximum(1f);
                        chart.getAxisLeft().setAxisMinimum(-1f);
                        chart.getAxisLeft().setAxisMaximum(1f);
                    } else {
                        chart.getXAxis().setAxisMinimum(0f);
                        chart.getXAxis().setAxisMaximum(1000f);
                        chart.getAxisLeft().setAxisMinimum(0f);
                        chart.getAxisLeft().setAxisMaximum(100f);
                        chart.getAxisRight().setAxisMinimum(-90f);
                        chart.getAxisRight().setAxisMaximum(90f);
                    }
                    dataSet.setValues(new ArrayList<>());
                    if (!isNyquistPlot) phaseDataSet.setValues(new ArrayList<>());
                    chart.getData().notifyDataChanged();
                    chart.notifyDataSetChanged();
                    chart.fitScreen();
                    chart.invalidate();
                    return;
                }

                if (isNyquistPlot) {
                    List<Entry> nyquistEntries = new ArrayList<>();
                    for (DataPoint_eis3e point : entriesCopy) {
                        nyquistEntries.add(point.toNyquistEntry());
                    }
                    Collections.sort(nyquistEntries, (e1, e2) -> Float.compare(e1.getX(), e2.getX()));

                    float minReal = nyquistEntries.get(0).getX();
                    float maxReal = nyquistEntries.get(nyquistEntries.size() - 1).getX();
                    float minImag = Collections.min(nyquistEntries, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY();
                    float maxImag = Collections.max(nyquistEntries, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY();

                    float realRange = maxReal - minReal;
                    float imagRange = maxImag - minImag;
                    float padding = 0.15f;
                    float realPadding = Math.max(realRange * padding, 0.1f);
                    float imagPadding = Math.max(imagRange * padding, 0.1f);

                    if (realRange == 0) {
                        minReal -= 1f;
                        maxReal += 1f;
                        realPadding = 0.1f;
                    }
                    if (imagRange == 0) {
                        minImag -= 1f;
                        maxImag += 1f;
                        imagPadding = 0.1f;
                    }

                    minReal -= realPadding;
                    maxReal += realPadding;
                    minImag -= imagPadding;
                    maxImag += imagPadding;

                    if (minReal > maxReal) {
                        float temp = minReal;
                        minReal = maxReal;
                        maxReal = temp;
                    }
                    if (minImag > maxImag) {
                        float temp = minImag;
                        minImag = maxImag;
                        maxImag = temp;
                    }

                    if (Math.abs(maxReal - minReal) < 0.01f) {
                        maxReal = minReal + 0.01f;
                    }
                    if (Math.abs(maxImag - minImag) < 0.01f) {
                        maxImag = minImag + 0.01f;
                    }

                    dataSet.setValues(nyquistEntries);
                    chart.getXAxis().setAxisMinimum(minReal);
                    chart.getXAxis().setAxisMaximum(maxReal);
                    chart.getAxisLeft().setAxisMinimum(minImag);
                    chart.getAxisLeft().setAxisMaximum(maxImag);
                    chart.getData().notifyDataChanged();
                    chart.notifyDataSetChanged();
                    chart.fitScreen();
                    chart.setVisibleXRangeMaximum(maxReal - minReal);
                    chart.setVisibleYRangeMaximum(maxImag - minImag, chart.getAxisLeft().getAxisDependency());
                    chart.moveViewToX(minReal);
                } else {
                    List<Entry> magnitudeEntries = new ArrayList<>();
                    List<Entry> phaseEntries = new ArrayList<>();
                    for (DataPoint_eis3e point : entriesCopy) {
                        magnitudeEntries.add(point.toBodeMagnitudeEntry());
                        phaseEntries.add(point.toBodePhaseEntry());
                    }
                    Collections.sort(magnitudeEntries, (e1, e2) -> Float.compare(e1.getX(), e2.getX()));
                    Collections.sort(phaseEntries, (e1, e2) -> Float.compare(e1.getX(), e2.getX()));

                    float minFreq = magnitudeEntries.get(0).getX();
                    float maxFreq = magnitudeEntries.get(magnitudeEntries.size() - 1).getX();
                    float minMag = Collections.min(magnitudeEntries, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY();
                    float maxMag = Collections.max(magnitudeEntries, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY();
                    float minPhase = Collections.min(phaseEntries, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY();
                    float maxPhase = Collections.max(phaseEntries, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY();

                    float freqRange = maxFreq - minFreq;
                    float magRange = maxMag - minMag;
                    float phaseRange = maxPhase - minPhase;
                    float padding = 0.15f;
                    float freqPadding = Math.max(freqRange * padding, 0.1f);
                    float magPadding = Math.max(magRange * padding, 0.1f);
                    float phasePadding = Math.max(phaseRange * padding, 0.1f);

                    if (freqRange == 0) {
                        minFreq = Math.max(0.1f, minFreq - 1f);
                        maxFreq += 1f;
                    }
                    if (magRange == 0) {
                        minMag -= 1f;
                        maxMag += 1f;
                    }
                    if (phaseRange == 0) {
                        minPhase -= 1f;
                        maxPhase += 1f;
                    }

                    minFreq = Math.max(0.1f, minFreq - freqPadding);
                    maxFreq += freqPadding;
                    minMag -= magPadding;
                    maxMag += magPadding;
                    minPhase -= phasePadding;
                    maxPhase += phasePadding;

                    dataSet.setValues(magnitudeEntries);
                    phaseDataSet.setValues(phaseEntries);
                    chart.getXAxis().setAxisMinimum(minFreq);
                    chart.getXAxis().setAxisMaximum(maxFreq);
                    chart.getAxisLeft().setAxisMinimum(minMag);
                    chart.getAxisLeft().setAxisMaximum(maxMag);
                    chart.getAxisRight().setAxisMinimum(minPhase);
                    chart.getAxisRight().setAxisMaximum(maxPhase);
                    chart.getData().notifyDataChanged();
                    chart.notifyDataSetChanged();
                    chart.fitScreen();
                    chart.setVisibleXRangeMaximum(maxFreq - minFreq);
                    chart.setVisibleYRangeMaximum(maxMag - minMag, YAxis.AxisDependency.LEFT);
                    chart.setVisibleYRangeMaximum(maxPhase - minPhase, YAxis.AxisDependency.RIGHT);
                    chart.moveViewToX(minFreq);
                }

                chart.invalidate();
            } catch (Exception e) {
                Log.e(TAG, "Chart update error: " + e.getMessage(), e);
            }
        });
    }

    private void status(String str) {
        if (!isUiAvailable()) return;
        String timestamp = new SimpleDateFormat("HH:mm:ss").format(new Date());
        Log.d(TAG, "[" + timestamp + "] " + str);
    }

    private boolean isUiAvailable() {
        return chart != null && chart.isShown() && getActivity() != null && !isDetached() && isAdded();
    }

    private void onRunError(Exception e) {
        Log.d(TAG, "Connection lost: " + e.getMessage());
        disconnect();
    }
}