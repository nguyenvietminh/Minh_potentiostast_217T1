package com.hoho.android.usbserial.examples;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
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

public class SWV extends Fragment {

    private enum UsbPermission { Unknown, Requested, Granted, Denied }

    private static final String INTENT_ACTION_GRANT_USB = BuildConfig.APPLICATION_ID + ".GRANT_USB";
    private static final int WRITE_WAIT_MILLIS = 2000;
    private static final int READ_WAIT_MILLIS = 1000;
    private static final int MAX_ENTRIES = 1000;
    private static final int MAX_BUFFER_SIZE = 1024 * 1024;
    private static final String TAG = "SWVFragment";

    private int deviceId, portNum, baudRate;
    private List<Entry> bufferVSW = new ArrayList<>(); // Voltage buffer
    private List<Entry> bufferCf = new ArrayList<>();  // Forward current
    private List<Entry> bufferCb = new ArrayList<>();  // Backward current
    private List<Entry> bufferCnet = Collections.synchronizedList(new ArrayList<>()); // Net current
    private List<Float> bufferCnetValues = new ArrayList<>(); // For smoothing
    private List<String> pendingLines = new ArrayList<>(); // To store incomplete pairs
    private CompletableFuture<Void> sendFuture = null;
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
    private LineDataSet dataSetForward; // For forward current
    private LineDataSet dataSetBackward; // For backward current
    private LineDataSet dataSetNet; // For net current
    private StringBuilder dataBuffer = new StringBuilder(1024);
    private UsbSerialPort usbSerialPort;
    private UsbPermission usbPermission = UsbPermission.Unknown;
    private boolean connected = false;
    private long lastChartUpdate = 0;
    private static final long CHART_UPDATE_INTERVAL = 100; // 100ms
    private boolean isReading = false;
    private float startVoltage = 0; // To track start voltage for data processing
    private float stepInputValue = 0; // To store step value from user input

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setHasOptionsMenu(true);
        setRetainInstance(true);
        deviceId = getArguments().getInt("device");
        portNum = getArguments().getInt("port");
        baudRate = getArguments().getInt("baud");
        synchronized (bufferCnet) {
            bufferCnet.clear();
        }
        bufferVSW.clear();
        bufferCf.clear();
        bufferCb.clear();
        bufferCnetValues.clear();
        pendingLines.clear();
        dataBuffer.setLength(0);
        Log.d(TAG, "Cleared buffers, pendingLines, and dataBuffer on create");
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
        View view = inflater.inflate(R.layout.swv, container, false);
        chart = view.findViewById(R.id.chart);
        if (chart == null) {
            Log.e(TAG, "UI elements missing: chart=" + (chart == null));
            return view;
        }
        setupChart();

        // Initialize input fields and button
        EditText startVolInput = view.findViewById(R.id.start_vol_input);
        EditText endVolInput = view.findViewById(R.id.end_vol_input);
        EditText stepInput = view.findViewById(R.id.step_input);
        EditText amplitudeInput = view.findViewById(R.id.amplitude_input);
        EditText freqInput = view.findViewById(R.id.freq_input);
        Button sendBtn = view.findViewById(R.id.send_btn);

        sendBtn.setOnClickListener(v -> {
            String startVolStr = startVolInput.getText().toString().trim();
            String endVolStr = endVolInput.getText().toString().trim();
            String stepStr = stepInput.getText().toString().trim();
            String amplitudeStr = amplitudeInput.getText().toString().trim();
            String freqStr = freqInput.getText().toString().trim();

            if (startVolStr.isEmpty() || endVolStr.isEmpty() || stepStr.isEmpty() ||
                    amplitudeStr.isEmpty() || freqStr.isEmpty()) {
                Toast.makeText(getActivity(), "All fields are required", Toast.LENGTH_SHORT).show();
                return;
            }

            try {
                float startVol = Float.parseFloat(startVolStr);
                float endVol = Float.parseFloat(endVolStr);
                float step = Float.parseFloat(stepStr);
                float amplitude = Float.parseFloat(amplitudeStr);
                float freq = Float.parseFloat(freqStr);

                if (step <= 0 || amplitude <= 0 || freq <= 0) {
                    Toast.makeText(getActivity(), "Step, amplitude, and frequency must be positive", Toast.LENGTH_SHORT).show();
                    return;
                }

                startVoltage = startVol; // Store start voltage
                stepInputValue = step; // Store step value
                String command = String.format(Locale.US, "4#%.3f?%.3f/%.3f|%.3f$%.1f!",
                        startVol, endVol, step, amplitude, freq);
                send(command);
            } catch (NumberFormatException e) {
                Toast.makeText(getActivity(), "Invalid number format", Toast.LENGTH_SHORT).show();
            }
        });

        return view;
    }

    private void setupChart() {
        chart.clear();
        chart.getDescription().setEnabled(true);
        chart.getDescription().setText("SWV");
        chart.setTouchEnabled(true);
        chart.setDragEnabled(true);
        chart.setScaleEnabled(true);
        chart.setPinchZoom(true);

        XAxis xAxis = chart.getXAxis();
        xAxis.setPosition(XAxis.XAxisPosition.BOTTOM);
        xAxis.setDrawGridLines(true);
        xAxis.setLabelCount(5, true);
        xAxis.setValueFormatter(new ValueFormatter() {
            @Override
            public String getAxisLabel(float value, AxisBase axis) {
                return String.format("%.2f mV", value);
            }
        });

        YAxis leftAxis = chart.getAxisLeft();
        leftAxis.setDrawGridLines(true);
        leftAxis.setLabelCount(5, true);
        leftAxis.setValueFormatter(new ValueFormatter() {
            @Override
            public String getAxisLabel(float value, AxisBase axis) {
                return String.format("%.2f mA", value);
            }
        });
        chart.getAxisRight().setEnabled(false);

        // Initialize three datasets
        dataSetForward = new LineDataSet(new ArrayList<>(), "If (mA)");
        dataSetForward.setDrawCircles(false);
        dataSetForward.setColor(Color.BLUE);
        dataSetForward.setDrawValues(false);
        dataSetForward.setMode(LineDataSet.Mode.LINEAR);

        dataSetBackward = new LineDataSet(new ArrayList<>(), "Ib (mA)");
        dataSetBackward.setDrawCircles(false);
        dataSetBackward.setColor(Color.GREEN);
        dataSetBackward.setDrawValues(false);
        dataSetBackward.setMode(LineDataSet.Mode.LINEAR);

        dataSetNet = new LineDataSet(new ArrayList<>(), "Net (mA)");
        dataSetNet.setDrawCircles(false);
        dataSetNet.setColor(Color.RED);
        dataSetNet.setDrawValues(false);
        dataSetNet.setMode(LineDataSet.Mode.LINEAR);

        LineData lineData = new LineData(dataSetForward, dataSetBackward, dataSetNet);
        chart.setData(lineData);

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
                synchronized (bufferCnet) {
                    bufferCnet.clear();
                }
                bufferVSW.clear();
                bufferCf.clear();
                bufferCb.clear();
                bufferCnetValues.clear();
                pendingLines.clear();
                dataBuffer.setLength(0);
                Log.d(TAG, "Cleared buffers, pendingLines, and dataBuffer");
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

        synchronized (bufferCnet) {
            if (bufferCnet.isEmpty()) {
                mainLooper.post(() -> Toast.makeText(getActivity(), "No data to export", Toast.LENGTH_SHORT).show());
                Log.d(TAG, "Export CSV failed: bufferCnet is empty");
                return;
            }
        }

        try {
            String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String fileName = "SWV_NetCurrentVsVoltage_" + timestamp + ".csv";
            File directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File file = new File(directory, fileName);

            try (FileOutputStream fos = new FileOutputStream(file)) {
                String header = "Voltage(V),Forward Current(mA),Backward Current(mA),Net Current(mA)\n";
                fos.write(header.getBytes());

                synchronized (bufferCnet) {
                    for (int i = 0; i < bufferCnet.size(); i++) {
                        String line = String.format(Locale.US, "%.3f,%.3f,%.3f,%.3f\n",
                                bufferVSW.get(i).getX(), bufferCf.get(i).getY(),
                                bufferCb.get(i).getY(), bufferCnet.get(i).getY());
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

    private void smoothDataSwvFilter(List<Float> data) {
        if (data.size() < 3) return;
        List<Float> temp = new ArrayList<>(data);
        data.set(0, temp.get(0));
        data.set(1, Math.round((temp.get(0) + temp.get(1)) / 2.0f * 1000) / 1000.0f);
        for (int i = 2; i < data.size(); i++) {
            data.set(i, Math.round((temp.get(i) + temp.get(i - 1) + temp.get(i - 2)) / 3.0f * 1000) / 1000.0f);
        }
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

        String[] lines = completeData.split("\n");
        pendingLines.addAll(Arrays.asList(lines));

        // Process pairs of lines
        while (pendingLines.size() >= 2) {
            String line1 = pendingLines.remove(0).trim();
            String line2 = pendingLines.remove(0).trim();

            if (line1.isEmpty() || line2.isEmpty()) {
                Log.d(TAG, "Empty line encountered, skipping: " + line1 + " or " + line2);
                continue;
            }
            if (line1.equals("a")) {
                Log.d(TAG, "Received echo: " + line1);
                if (sendFuture != null) {
                    sendFuture.thenRun(this::updateChart);
                    sendFuture = null;
                }
                // Check if line2 is also an echo or valid data
                if (line2.equals("a")) {
                    Log.d(TAG, "Received echo: " + line2);
                    continue;
                }
                pendingLines.add(0, line2); // Put line2 back for next pair
                continue;
            }
            if (!line1.matches("\\d+;-?\\d+\\.\\d+.*") || !line2.matches("\\d+;-?\\d+\\.\\d+.*")) {
                Log.d(TAG, "Invalid data format: " + line1 + " or " + line2);
                continue;
            }
            try {
                String[] parts1 = line1.split(";");
                String[] parts2 = line2.split(";");
                if (parts1.length != 2 || parts2.length != 2) {
                    Log.d(TAG, "Invalid data parts: " + line1 + " or " + line2);
                    continue;
                }
                int index1 = Integer.parseInt(parts1[0].trim());
                int index2 = Integer.parseInt(parts2[0].trim());
                float current1 = Float.parseFloat(parts1[1].trim());
                float current2 = Float.parseFloat(parts2[1].trim());

                // Ensure indices are sequential for a pair (e.g., 0 and 1)
                if (index2 != index1 + 1) {
                    Log.w(TAG, "Non-sequential indices: " + index1 + ", " + index2 + ", re-adding to pending");
                    pendingLines.add(0, line2);
                    pendingLines.add(0, line1);
                    break;
                }

                if (stepInputValue == 0) {
                    Log.w(TAG, "Step value not set, skipping data processing");
                    mainLooper.post(() -> Toast.makeText(getActivity(), "Please set measurement parameters first", Toast.LENGTH_SHORT).show());
                    return;
                }

                float voltage = startVoltage + (index1 / 2.0f) * stepInputValue;
                float netCurrent = current1 - current2;

                synchronized (bufferCnet) {
                    if (bufferCnet.size() >= MAX_ENTRIES) {
                        bufferVSW.remove(0);
                        bufferCf.remove(0);
                        bufferCb.remove(0);
                        bufferCnet.remove(0);
                        bufferCnetValues.remove(0);
                    }
                    bufferVSW.add(new Entry(voltage, voltage));
                    bufferCf.add(new Entry(voltage, current1));
                    bufferCb.add(new Entry(voltage, current2));
                    bufferCnetValues.add(netCurrent);
                    smoothDataSwvFilter(bufferCnetValues);
                    bufferCnet.add(new Entry(voltage, bufferCnetValues.get(bufferCnetValues.size() - 1)));
                }

                mainLooper.post(this::updateChart);
            } catch (NumberFormatException e) {
                Log.d(TAG, "Data parse error: " + line1 + " or " + line2);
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
                List<Entry> forwardCopy, backwardCopy, netCopy;
                synchronized (bufferCnet) {
                    forwardCopy = new ArrayList<>(bufferCf);
                    backwardCopy = new ArrayList<>(bufferCb);
                    netCopy = new ArrayList<>(bufferCnet);
                }

                if (netCopy.isEmpty() || forwardCopy.isEmpty() || backwardCopy.isEmpty()) {
                    Log.d(TAG, "No data to plot, resetting chart to default range");
                    chart.getXAxis().setAxisMinimum(-1f);
                    chart.getXAxis().setAxisMaximum(1f);
                    chart.getAxisLeft().setAxisMinimum(-0.1f);
                    chart.getAxisLeft().setAxisMaximum(0.1f);
                    dataSetForward.setValues(new ArrayList<>());
                    dataSetBackward.setValues(new ArrayList<>());
                    dataSetNet.setValues(new ArrayList<>());
                    chart.getData().notifyDataChanged();
                    chart.notifyDataSetChanged();
                    chart.invalidate();
                    return;
                }

                // Sort all datasets by voltage
                Collections.sort(forwardCopy, (e1, e2) -> Float.compare(e1.getX(), e2.getX()));
                Collections.sort(backwardCopy, (e1, e2) -> Float.compare(e1.getX(), e2.getX()));
                Collections.sort(netCopy, (e1, e2) -> Float.compare(e1.getX(), e2.getX()));

                // Calculate axis ranges based on all datasets
                float minVoltage = Math.min(Math.min(forwardCopy.get(0).getX(), backwardCopy.get(0).getX()), netCopy.get(0).getX());
                float maxVoltage = Math.max(Math.max(forwardCopy.get(forwardCopy.size() - 1).getX(), backwardCopy.get(backwardCopy.size() - 1).getX()), netCopy.get(netCopy.size() - 1).getX());
                float minCurrent = Math.min(
                        Math.min(Collections.min(forwardCopy, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY(),
                                Collections.min(backwardCopy, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY()),
                        Collections.min(netCopy, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY());
                float maxCurrent = Math.max(
                        Math.max(Collections.max(forwardCopy, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY(),
                                Collections.max(backwardCopy, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY()),
                        Collections.max(netCopy, (e1, e2) -> Float.compare(e1.getY(), e2.getY())).getY());

                float voltageRange = maxVoltage - minVoltage;
                float currentRange = maxCurrent - minCurrent;
                float padding = 0.15f;
                float voltagePadding = Math.max(voltageRange * padding, 0.01f);
                float currentPadding = Math.max(currentRange * padding, 0.001f);

                if (voltageRange == 0) {
                    minVoltage -= 0.1f;
                    maxVoltage += 0.1f;
                }
                if (currentRange == 0) {
                    minCurrent -= 0.01f;
                    maxCurrent += 0.01f;
                }

                minVoltage -= voltagePadding;
                maxVoltage += voltagePadding;
                minCurrent -= currentPadding;
                maxCurrent += currentPadding;

                if (minVoltage > maxVoltage) {
                    float temp = minVoltage;
                    minVoltage = maxVoltage;
                    maxVoltage = temp;
                }
                if (minCurrent > maxCurrent) {
                    float temp = minCurrent;
                    minCurrent = maxCurrent;
                    maxCurrent = temp;
                }

                if (Math.abs(maxVoltage - minVoltage) < 0.01f) {
                    maxVoltage = minVoltage + 0.01f;
                }
                if (Math.abs(maxCurrent - minCurrent) < 0.001f) {
                    maxCurrent = minCurrent + 0.001f;
                }

                // Update chart data
                dataSetForward.setValues(forwardCopy);
                dataSetBackward.setValues(backwardCopy);
                dataSetNet.setValues(netCopy);
                chart.getXAxis().setAxisMinimum(minVoltage);
                chart.getXAxis().setAxisMaximum(maxVoltage);
                chart.getAxisLeft().setAxisMinimum(minCurrent);
                chart.getAxisLeft().setAxisMaximum(maxCurrent);
                chart.getData().notifyDataChanged();
                chart.notifyDataSetChanged();
                chart.invalidate();
            } catch (Exception e) {
                Log.e(TAG, "Chart update error: " + e.getMessage(), e);
                mainLooper.post(() -> Toast.makeText(getActivity(), "Chart update failed: " + e.getMessage(), Toast.LENGTH_SHORT).show());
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
