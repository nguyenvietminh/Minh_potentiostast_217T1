package com.hoho.android.usbserial.examples;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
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

import com.github.mikephil.charting.BuildConfig;
import com.github.mikephil.charting.charts.LineChart;
import com.github.mikephil.charting.components.XAxis;
import com.github.mikephil.charting.data.Entry;
import com.github.mikephil.charting.data.LineData;
import com.github.mikephil.charting.data.LineDataSet;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class EIS3E extends Fragment {

    private enum UsbPermission { Unknown, Requested, Granted, Denied }

    private static final String INTENT_ACTION_GRANT_USB = BuildConfig.APPLICATION_ID + ".GRANT_USB";
    private static final int WRITE_WAIT_MILLIS = 2000;
    private static final int READ_WAIT_MILLIS = 0;
    private static final int MAX_ENTRIES = 1000;
    private static final int MAX_BUFFER_SIZE = 1024 * 1024;
    private static final String TAG = "TerminalFragment";

    private int deviceId, portNum, baudRate;
    private int currentIndex = 0;
    private CompletableFuture<Void> sendFuture = null;
    private List<Entry> rawEntries = Collections.synchronizedList(new ArrayList<>());
    private List<Entry> bodeMagnitudeEntries = Collections.synchronizedList(new ArrayList<>());
    private List<Entry> bodePhaseEntries = Collections.synchronizedList(new ArrayList<>());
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
    private LineChart nyquistChart;
    private LineChart bodeChart;
    private LineDataSet nyquistDataSet;
    private LineDataSet bodeMagnitudeDataSet;
    private LineDataSet bodePhaseDataSet;
    private List<Entry> entries = Collections.synchronizedList(new ArrayList<>());
    private StringBuilder dataBuffer = new StringBuilder(1024);
    private UsbSerialPort usbSerialPort;
    private UsbPermission usbPermission = UsbPermission.Unknown;
    private boolean connected = false;
    private long lastChartUpdate = 0;
    private static final long CHART_UPDATE_INTERVAL = 100; // 100ms
    private boolean isReading = false;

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
        synchronized (bodeMagnitudeEntries) {
            bodeMagnitudeEntries.clear();
        }
        synchronized (bodePhaseEntries) {
            bodePhaseEntries.clear();
        }
        currentIndex = 0;
        dataBuffer.setLength(0);
        Log.d(TAG, "Cleared rawEntries, entries, bodeMagnitudeEntries, bodePhaseEntries, and dataBuffer on create");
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
        nyquistChart = view.findViewById(R.id.nyquist_chart);
        bodeChart = view.findViewById(R.id.bode_chart);
        EditText startFreqEdit = view.findViewById(R.id.start_freq);
        EditText endFreqEdit = view.findViewById(R.id.end_freq);
        EditText numPointsEdit = view.findViewById(R.id.num_points);
        EditText numScansEdit = view.findViewById(R.id.num_scans);
        RadioGroup freqModeGroup = view.findViewById(R.id.freq_mode_group);
        RadioGroup electrodeModeGroup = view.findViewById(R.id.electrode_mode_group);
        Button sendBtn = view.findViewById(R.id.send_btn);

        if (nyquistChart == null || bodeChart == null || startFreqEdit == null || endFreqEdit == null ||
                numPointsEdit == null || numScansEdit == null || freqModeGroup == null ||
                electrodeModeGroup == null || sendBtn == null) {
            Log.e(TAG, "UI elements missing");
            return view;
        }
        setupCharts();

        sendBtn.setOnClickListener(v -> {
            String startFreq = startFreqEdit.getText().toString().trim();
            String endFreq = endFreqEdit.getText().toString().trim();
            String numPoints = numPointsEdit.getText().toString().trim();
            String numScans = numScansEdit.getText().toString().trim();
            int freqMode = freqModeGroup.getCheckedRadioButtonId() == R.id.sweep_mode ? 1 : 0;
            int electrodeMode = electrodeModeGroup.getCheckedRadioButtonId() == R.id.two_electrode_mode ? 2 : 3;

            // Validate inputs
            if (startFreq.isEmpty() || endFreq.isEmpty() || numPoints.isEmpty() || numScans.isEmpty()) {
                Toast.makeText(getActivity(), "Please fill all fields", Toast.LENGTH_SHORT).show();
                return;
            }

            try {
                float start = Float.parseFloat(startFreq);
                float end = Float.parseFloat(endFreq);
                int points = Integer.parseInt(numPoints);
                int scans = Integer.parseInt(numScans);

                if (start <= 0 || end <= start || points <= 0 || scans <= 0) {
                    Toast.makeText(getActivity(), "Invalid input values", Toast.LENGTH_SHORT).show();
                    return;
                }

                // Format command: 2#startFreq?endFreq/numPoints|numScans$freqMode! or 3#...
                String command = String.format(Locale.US, "%d#%.0f?%.0f/%d|%d$%d!",
                        electrodeMode, start, end, points, scans, freqMode);
                send(command);
            } catch (NumberFormatException e) {
                Toast.makeText(getActivity(), "Invalid number format", Toast.LENGTH_SHORT).show();
            }
        });

        return view;
    }

    private void setupCharts() {
        // Setup Nyquist Chart
        nyquistChart.getDescription().setText("Nyquist Plot");
        nyquistChart.setTouchEnabled(true);
        nyquistChart.setDragEnabled(true);
        nyquistChart.setScaleEnabled(true);
        nyquistChart.setPinchZoom(true);

        XAxis nyquistXAxis = nyquistChart.getXAxis();
        nyquistXAxis.setPosition(XAxis.XAxisPosition.BOTTOM);
        nyquistXAxis.setDrawGridLines(true);
        nyquistXAxis.setLabelCount(5, true);
        nyquistXAxis.setAxisMinimum(0f);
        nyquistXAxis.setAxisMaximum(10f);

        nyquistChart.getAxisLeft().setDrawGridLines(true);
        nyquistChart.getAxisLeft().setLabelCount(5, true);
        nyquistChart.getAxisLeft().setAxisMinimum(-5f);
        nyquistChart.getAxisLeft().setAxisMaximum(5f);
        nyquistChart.getAxisRight().setEnabled(false);

        nyquistDataSet = new LineDataSet(entries, "Nyquist Data");
        nyquistDataSet.setDrawCircles(true);
        nyquistDataSet.setCircleRadius(3f);
        nyquistDataSet.setColor(Color.RED);
        nyquistDataSet.setCircleColor(Color.RED);
        nyquistDataSet.setDrawValues(false);
        nyquistDataSet.setMode(LineDataSet.Mode.LINEAR);
        nyquistChart.setData(new LineData(nyquistDataSet));
        nyquistChart.invalidate();

        // Setup Bode Chart
        bodeChart.getDescription().setText("Bode Plot");
        bodeChart.setTouchEnabled(true);
        bodeChart.setDragEnabled(true);
        bodeChart.setScaleEnabled(true);
        bodeChart.setPinchZoom(true);

        XAxis bodeXAxis = bodeChart.getXAxis();
        bodeXAxis.setPosition(XAxis.XAxisPosition.BOTTOM);
        bodeXAxis.setDrawGridLines(true);
        bodeXAxis.setLabelCount(5, true);
        bodeXAxis.setAxisMinimum(0f);
        bodeXAxis.setAxisMaximum(10000f);
        bodeXAxis.setValueFormatter(new com.github.mikephil.charting.formatter.ValueFormatter() {
            @Override
            public String getFormattedValue(float value) {
                return String.format(Locale.US, "%.0f Hz", value);
            }
        });

        bodeChart.getAxisLeft().setDrawGridLines(true);
        bodeChart.getAxisLeft().setLabelCount(5, true);
        bodeChart.getAxisLeft().setAxisMinimum(0f);
        bodeChart.getAxisLeft().setAxisMaximum(100f);
        bodeChart.getAxisLeft().setValueFormatter(new com.github.mikephil.charting.formatter.ValueFormatter() {
            @Override
            public String getFormattedValue(float value) {
                return String.format(Locale.US, "%.0f Ω", value);
            }
        });

        bodeChart.getAxisRight().setEnabled(true);
        bodeChart.getAxisRight().setDrawGridLines(true);
        bodeChart.getAxisRight().setLabelCount(5, true);
        bodeChart.getAxisRight().setAxisMinimum(-180f);
        bodeChart.getAxisRight().setAxisMaximum(180f);
        bodeChart.getAxisRight().setValueFormatter(new com.github.mikephil.charting.formatter.ValueFormatter() {
            @Override
            public String getFormattedValue(float value) {
                return String.format(Locale.US, "%.0f °", value);
            }
        });

        bodeMagnitudeDataSet = new LineDataSet(bodeMagnitudeEntries, "Impedance");
        bodeMagnitudeDataSet.setColor(Color.BLUE);
        bodeMagnitudeDataSet.setDrawCircles(true);
        bodeMagnitudeDataSet.setCircleRadius(3f);
        bodeMagnitudeDataSet.setCircleColor(Color.BLUE);
        bodeMagnitudeDataSet.setDrawValues(false);
        bodeMagnitudeDataSet.setMode(LineDataSet.Mode.LINEAR);
        bodeMagnitudeDataSet.setAxisDependency(com.github.mikephil.charting.components.YAxis.AxisDependency.LEFT);

        bodePhaseDataSet = new LineDataSet(bodePhaseEntries, "Phase");
        bodePhaseDataSet.setColor(Color.GREEN);
        bodePhaseDataSet.setDrawCircles(true);
        bodePhaseDataSet.setCircleRadius(3f);
        bodePhaseDataSet.setCircleColor(Color.GREEN);
        bodePhaseDataSet.setDrawValues(false);
        bodePhaseDataSet.setMode(LineDataSet.Mode.LINEAR);
        bodePhaseDataSet.setAxisDependency(com.github.mikephil.charting.components.YAxis.AxisDependency.RIGHT);

        LineData bodeData = new LineData(bodeMagnitudeDataSet, bodePhaseDataSet);
        bodeChart.setData(bodeData);
        bodeChart.invalidate();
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
                synchronized (bodeMagnitudeEntries) {
                    bodeMagnitudeEntries.clear();
                }
                synchronized (bodePhaseEntries) {
                    bodePhaseEntries.clear();
                }
                dataBuffer.setLength(0);
                currentIndex = 0;

                Log.d(TAG, "Cleared rawEntries, entries, bodeMagnitudeEntries, bodePhaseEntries, and dataBuffer");
                updateCharts();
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
            String fileName = "EIS_Bode_Data_" + timestamp + ".csv";
            File directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File file = new File(directory, fileName);

            try (FileOutputStream fos = new FileOutputStream(file)) {
                String header = "Frequency,Impedance,Phase,Real,Imag\n";
                fos.write(header.getBytes());

                synchronized (entries) {
                    synchronized (bodeMagnitudeEntries) {
                        synchronized (bodePhaseEntries) {
                            for (int i = 0; i < entries.size() && i < bodeMagnitudeEntries.size() && i < bodePhaseEntries.size(); i++) {
                                Entry nyquistEntry = entries.get(i);
                                Entry magnitudeEntry = bodeMagnitudeEntries.get(i);
                                Entry phaseEntry = bodePhaseEntries.get(i);
                                String line = String.format(Locale.US, "%.2f,%.2f,%.2f,%.2f,%.2f\n",
                                        magnitudeEntry.getX(), magnitudeEntry.getY(), phaseEntry.getY(),
                                        nyquistEntry.getX(), nyquistEntry.getY());
                                fos.write(line.getBytes());
                            }
                        }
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
                mainLooper.post(() -> Toast.makeText(getActivity(), "Not connected or USB port not initialized", Toast.LENGTH_SHORT).show());
            }
            return;
        }
        sendFuture = CompletableFuture.runAsync(() -> {
            try {
                Log.d(TAG, "Sending data: " + str);
                byte[] data = (str + '\n').getBytes();
                usbSerialPort.write(data, WRITE_WAIT_MILLIS);
            } catch (Exception e) {
                if (isUiAvailable()) {
                    mainLooper.post(() -> onRunError(e));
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
            byte[] buffer = new byte[4096];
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
        String receivedText = new String(data, 0, len).replaceAll("[^\\x20-\\x7E\\n]", "");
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
                    sendFuture.thenRun(this::updateCharts);
                    sendFuture = null;
                }
                continue;
            }
            if (!line.matches("-?\\d+\\.\\d*;-?\\d+\\.\\d*;-?\\d+\\.\\d*")) {
                Log.d(TAG, "Invalid data format: " + line);
                continue;
            }
            try {
                String[] parts = line.split(";");
                if (parts.length != 3) {
                    Log.d(TAG, "Invalid data parts: " + line);
                    continue;
                }
                float fre = Float.parseFloat(parts[0].trim());
                float impedance = Float.parseFloat(parts[1].trim());
                float phase = Float.parseFloat(parts[2].trim());

                float real = (float) (impedance * Math.cos(Math.toRadians(phase)));
                float imag = (float) (impedance * Math.sin(Math.toRadians(phase)));

                synchronized (rawEntries) {
                    if (rawEntries.size() >= MAX_ENTRIES) rawEntries.remove(0);
                    rawEntries.add(new Entry(real, -imag)); // dấu trừ để đảo ngược trong nyquist
                }

                synchronized (rawEntries) {
                    if (rawEntries.size() >= 3) {
                        int size = rawEntries.size();
                        Entry prev = rawEntries.get(size - 3);
                        Entry curr = rawEntries.get(size - 2);
                        Entry next = rawEntries.get(size - 1);

                        float filteredReal = (prev.getX() + curr.getX() + next.getX()) / 3.0f;
                        float filteredImag = (prev.getY() + curr.getY() + next.getY()) / 3.0f;

                        synchronized (entries) {
                            if (entries.size() >= MAX_ENTRIES) entries.remove(0);
                            entries.add(new Entry(filteredReal, filteredImag));
                        }

                        synchronized (bodeMagnitudeEntries) {
                            if (bodeMagnitudeEntries.size() >= MAX_ENTRIES) bodeMagnitudeEntries.remove(0);
                            bodeMagnitudeEntries.add(new Entry(fre, impedance));
                        }

                        synchronized (bodePhaseEntries) {
                            if (bodePhaseEntries.size() >= MAX_ENTRIES) bodePhaseEntries.remove(0);
                            bodePhaseEntries.add(new Entry(fre, phase));
                        }

                        currentIndex++;
                        mainLooper.post(this::updateCharts);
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

    private void updateCharts() {
        if (!isUiAvailable()) return;
        long currentTime = System.currentTimeMillis();
        if (currentTime - lastChartUpdate < CHART_UPDATE_INTERVAL) return;
        lastChartUpdate = currentTime;

        mainLooper.post(() -> {
            try {
                // Update Nyquist Chart
                List<Entry> nyquistEntriesCopy;
                synchronized (entries) {
                    nyquistEntriesCopy = new ArrayList<>(entries);
                    Collections.sort(nyquistEntriesCopy, (e1, e2) -> Float.compare(e1.getX(), e2.getX()));
                }

                if (nyquistEntriesCopy.isEmpty()) {
                    Log.d(TAG, "No data for Nyquist plot, resetting to default range");
                    nyquistChart.getXAxis().setAxisMinimum(-1f);
                    nyquistChart.getXAxis().setAxisMaximum(1f);
                    nyquistChart.getAxisLeft().setAxisMinimum(-1f);
                    nyquistChart.getAxisLeft().setAxisMaximum(1f);
                    nyquistDataSet.setValues(new ArrayList<>());
                    nyquistChart.getData().notifyDataChanged();
                    nyquistChart.notifyDataSetChanged();
                    nyquistChart.fitScreen();
                    nyquistChart.invalidate();
                } else {
                    float minReal = nyquistEntriesCopy.get(0).getX();
                    float maxReal = nyquistEntriesCopy.get(nyquistEntriesCopy.size() - 1).getX();
                    float minImag = Collections.min(nyquistEntriesCopy, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY();
                    float maxImag = Collections.max(nyquistEntriesCopy, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY();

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

                    nyquistDataSet.setValues(nyquistEntriesCopy);
                    nyquistChart.getData().notifyDataChanged();
                    nyquistChart.getXAxis().setAxisMinimum(minReal);
                    nyquistChart.getXAxis().setAxisMaximum(maxReal);
                    nyquistChart.getAxisLeft().setAxisMinimum(minImag);
                    nyquistChart.getAxisLeft().setAxisMaximum(maxImag);
                    nyquistChart.notifyDataSetChanged();
                    nyquistChart.fitScreen();
                    nyquistChart.setVisibleXRangeMaximum(maxReal - minReal);
                    nyquistChart.setVisibleYRangeMaximum(maxImag - minImag, nyquistChart.getAxisLeft().getAxisDependency());
                    nyquistChart.moveViewToX(minReal);
                    nyquistChart.invalidate();
                }

                // Update Bode Chart
                List<Entry> bodeMagnitudeCopy;
                List<Entry> bodePhaseCopy;
                synchronized (bodeMagnitudeEntries) {
                    bodeMagnitudeCopy = new ArrayList<>(bodeMagnitudeEntries);
                    Collections.sort(bodeMagnitudeCopy, (e1, e2) -> Float.compare(e1.getX(), e2.getX()));
                }
                synchronized (bodePhaseEntries) {
                    bodePhaseCopy = new ArrayList<>(bodePhaseEntries);
                    Collections.sort(bodePhaseCopy, (e1, e2) -> Float.compare(e1.getX(), e2.getX()));
                }

                if (bodeMagnitudeCopy.isEmpty() || bodePhaseCopy.isEmpty()) {
                    Log.d(TAG, "No data for Bode plot, resetting to default range");
                    bodeChart.getXAxis().setAxisMinimum(0f);
                    bodeChart.getXAxis().setAxisMaximum(10000f);
                    bodeChart.getAxisLeft().setAxisMinimum(0f);
                    bodeChart.getAxisLeft().setAxisMaximum(100f);
                    bodeChart.getAxisRight().setAxisMinimum(-180f);
                    bodeChart.getAxisRight().setAxisMaximum(180f);
                    bodeMagnitudeDataSet.setValues(new ArrayList<>());
                    bodePhaseDataSet.setValues(new ArrayList<>());
                    bodeChart.getData().notifyDataChanged();
                    bodeChart.notifyDataSetChanged();
                    bodeChart.fitScreen();
                    bodeChart.invalidate();
                } else {
                    float minFreq = bodeMagnitudeCopy.get(0).getX();
                    float maxFreq = bodeMagnitudeCopy.get(bodeMagnitudeCopy.size() - 1).getX();
                    float minImpedance = Collections.min(bodeMagnitudeCopy, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY();
                    float maxImpedance = Collections.max(bodeMagnitudeCopy, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY();
                    float minPhase = Collections.min(bodePhaseCopy, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY();
                    float maxPhase = Collections.max(bodePhaseCopy, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY();

                    float freqRange = maxFreq - minFreq;
                    float impedanceRange = maxImpedance - minImpedance;
                    float phaseRange = maxPhase - minPhase;
                    float padding = 0.15f;
                    float freqPadding = Math.max(freqRange * padding, 0.1f);
                    float impedancePadding = Math.max(impedanceRange * padding, 0.1f);
                    float phasePadding = Math.max(phaseRange * padding, 0.1f);

                    if (freqRange == 0) {
                        minFreq -= 1f;
                        maxFreq += 1f;
                        freqPadding = 0.1f;
                    }
                    if (impedanceRange == 0) {
                        minImpedance -= 1f;
                        maxImpedance += 1f;
                        impedancePadding = 0.1f;
                    }
                    if (phaseRange == 0) {
                        minPhase -= 10f;
                        maxPhase += 10f;
                        phasePadding = 0.1f;
                    }

                    minFreq -= freqPadding;
                    maxFreq += freqPadding;
                    minImpedance -= impedancePadding;
                    maxImpedance += impedancePadding;
                    minPhase -= phasePadding;
                    maxPhase += phasePadding;

                    if (minFreq > maxFreq) {
                        float temp = minFreq;
                        minFreq = maxFreq;
                        maxFreq = temp;
                    }
                    if (minImpedance > maxImpedance) {
                        float temp = minImpedance;
                        minImpedance = maxImpedance;
                        maxImpedance = temp;
                    }
                    if (minPhase > maxPhase) {
                        float temp = minPhase;
                        minPhase = maxPhase;
                        maxPhase = temp;
                    }

                    if (Math.abs(maxFreq - minFreq) < 0.01f) {
                        maxFreq = minFreq + 0.01f;
                    }
                    if (Math.abs(maxImpedance - minImpedance) < 0.01f) {
                        maxImpedance = minImpedance + 0.01f;
                    }
                    if (Math.abs(maxPhase - minPhase) < 0.01f) {
                        maxPhase = minPhase + 0.01f;
                    }

                    bodeMagnitudeDataSet.setValues(bodeMagnitudeCopy);
                    bodePhaseDataSet.setValues(bodePhaseCopy);
                    bodeChart.getData().notifyDataChanged();
                    bodeChart.getXAxis().setAxisMinimum(minFreq);
                    bodeChart.getXAxis().setAxisMaximum(maxFreq);
                    bodeChart.getAxisLeft().setAxisMinimum(minImpedance);
                    bodeChart.getAxisLeft().setAxisMaximum(maxImpedance);
                    bodeChart.getAxisRight().setAxisMinimum(minPhase);
                    bodeChart.getAxisRight().setAxisMaximum(maxPhase);
                    bodeChart.notifyDataSetChanged();
                    bodeChart.fitScreen();
                    bodeChart.setVisibleXRangeMaximum(maxFreq - minFreq);
                    bodeChart.setVisibleYRangeMaximum(maxImpedance - minImpedance, bodeChart.getAxisLeft().getAxisDependency());
                    bodeChart.setVisibleYRangeMaximum(maxPhase - minPhase, bodeChart.getAxisRight().getAxisDependency());
                    bodeChart.moveViewToX(minFreq);
                    bodeChart.invalidate();
                }
            } catch (Exception e) {
                Log.e(TAG, "Charts update error: " + e.getMessage(), e);
            }
        });
    }

    private void status(String str) {
        if (!isUiAvailable()) return;
        String timestamp = new SimpleDateFormat("HH:mm:ss").format(new Date());
        Log.d(TAG, "[" + timestamp + "] " + str);
    }

    private boolean isUiAvailable() {
        return nyquistChart != null && bodeChart != null && nyquistChart.isShown() && bodeChart.isShown() && getActivity() != null && !isDetached() && isAdded();
    }

    private void onRunError(Exception e) {
        Log.d(TAG, "Connection lost: " + e.getMessage());
        disconnect();
    }
}