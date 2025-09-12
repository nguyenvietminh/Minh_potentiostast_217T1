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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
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
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import lecho.lib.hellocharts.model.Axis;
import lecho.lib.hellocharts.model.AxisValue;
import lecho.lib.hellocharts.model.Line;
import lecho.lib.hellocharts.model.LineChartData;
import lecho.lib.hellocharts.model.PointValue;
import lecho.lib.hellocharts.model.Viewport;
import lecho.lib.hellocharts.view.LineChartView;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import java.util.concurrent.CopyOnWriteArrayList;

public class CV extends Fragment {

    private enum UsbPermission { Unknown, Requested, Granted, Denied }

    private static final String INTENT_ACTION_GRANT_USB = BuildConfig.APPLICATION_ID + ".GRANT_USB";
    private static final int WRITE_WAIT_MILLIS = 2000;
    private static final int READ_WAIT_MILLIS = 0;
    private static final int MAX_BUFFER_SIZE = 1024 * 1024 * 2;
    private static final String TAG = "CVFragment";

    private int deviceId, portNum, baudRate;
    private List<List<PointValue>> entriesByCycle = new CopyOnWriteArrayList<>(); // Dữ liệu cho từng chu kỳ
    private List<List<Double>> voltagesByCycle = new CopyOnWriteArrayList<>(); // Điện áp cho từng chu kỳ
    private List<List<Double>> currentRawByCycle = new CopyOnWriteArrayList<>(); // Dòng thô cho từng chu kỳ
    private List<List<Double>> currentFilteredByCycle = new CopyOnWriteArrayList<>(); // Dòng lọc cho từng chu kỳ
    private List<String> bufferSerial = new CopyOnWriteArrayList<>();
    private int receiverCount = 0;
    private int expectedSamples = 0;
    private boolean isReceiving = false;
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
    private LineChartView lineChart;
    private ProgressBar progressBar;
    private TextView progressText;
    private StringBuilder dataBuffer = new StringBuilder(1024);
    private UsbSerialPort usbSerialPort;
    private UsbPermission usbPermission = UsbPermission.Unknown;
    private boolean connected = false;
    private long lastChartUpdate = 0;
    private static final long CHART_UPDATE_INTERVAL = 100;
    private boolean isReading = false;
    private int startVoltage, endVoltage, stepVoltage, repeatTimes, numStep;
    // Mảng màu cho các chu kỳ
    private final int[] colors = {
            android.graphics.Color.parseColor("#FF0000"), // Đỏ
            android.graphics.Color.parseColor("#0000FF"), // Xanh dương
            android.graphics.Color.parseColor("#00FF00"), // Xanh lá
            android.graphics.Color.parseColor("#800080"), // Tím
            android.graphics.Color.parseColor("#FFA500"), // Cam
            android.graphics.Color.parseColor("#00FFFF"), // Xanh lam
            android.graphics.Color.parseColor("#FF00FF")  // Hồng
    };

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setHasOptionsMenu(true);
        setRetainInstance(true);
        deviceId = getArguments().getInt("device");
        portNum = getArguments().getInt("port");
        baudRate = getArguments().getInt("baud");
        entriesByCycle.clear();
        voltagesByCycle.clear();
        currentRawByCycle.clear();
        currentFilteredByCycle.clear();
        bufferSerial.clear();
        dataBuffer.setLength(0);
        Log.d(TAG, "Cleared all buffers and dataBuffer on create");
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
        View view = inflater.inflate(R.layout.cv, container, false);
        lineChart = view.findViewById(R.id.line_chart);
        progressBar = view.findViewById(R.id.progress_bar);
        progressText = view.findViewById(R.id.progress_text);
        if (lineChart == null || progressBar == null || progressText == null) {
            Log.e(TAG, "UI elements missing: lineChart=" + (lineChart == null) + ", progressBar=" + (progressBar == null) + ", progressText=" + (progressText == null));
            return view;
        }
        setupChart();

        EditText startVolInput = view.findViewById(R.id.start_vol_input);
        EditText endVolInput = view.findViewById(R.id.end_vol_input);
        EditText stepVolInput = view.findViewById(R.id.step_vol_input);
        EditText repeatTimeInput = view.findViewById(R.id.repeat_time_input);
        Button sendBtn = view.findViewById(R.id.send_btn);

        sendBtn.setOnClickListener(v -> {
            String startVolStr = startVolInput.getText().toString().trim();
            String endVolStr = endVolInput.getText().toString().trim();
            String stepVolStr = stepVolInput.getText().toString().trim();
            String repeatTimeStr = repeatTimeInput.getText().toString().trim();

            if (startVolStr.isEmpty() || endVolStr.isEmpty() || stepVolStr.isEmpty() || repeatTimeStr.isEmpty()) {
                Toast.makeText(getActivity(), "All fields are required", Toast.LENGTH_SHORT).show();
                return;
            }

            try {
                startVoltage = Integer.parseInt(startVolStr);
                endVoltage = Integer.parseInt(endVolStr);
                stepVoltage = Integer.parseInt(stepVolStr);
                repeatTimes = Integer.parseInt(repeatTimeStr);

                if (stepVoltage <= 0) {
                    Toast.makeText(getActivity(), "Step voltage must be positive", Toast.LENGTH_SHORT).show();
                    return;
                }

                if (repeatTimes <= 0) {
                    Toast.makeText(getActivity(), "Repeat times must be positive", Toast.LENGTH_SHORT).show();
                    return;
                }

                if (startVoltage >= endVoltage) {
                    Toast.makeText(getActivity(), "Start voltage must be less than End voltage", Toast.LENGTH_SHORT).show();
                    return;
                }

                numStep = ((endVoltage - startVoltage) / stepVoltage + 1) * 2;
                if (numStep > 10000) {
                    Toast.makeText(getActivity(), "Too many points: " + numStep, Toast.LENGTH_SHORT).show();
                    return;
                }

                String command = String.format(Locale.US, "1#%d?%d/%d|%d$0!", -endVoltage, -startVoltage, numStep, repeatTimes);
                Log.d(TAG, "Command parameters: startVoltage=" + startVoltage + ", endVoltage=" + endVoltage + ", stepVoltage=" + stepVoltage + ", repeatTimes=" + repeatTimes);
                bufferSerial.clear();
                receiverCount = 0;
                expectedSamples = numStep * repeatTimes;
                isReceiving = true;
                progressBar.setProgress(0);
                progressBar.setVisibility(View.VISIBLE);
                progressText.setText("0%");
                progressText.setVisibility(View.VISIBLE);
                entriesByCycle.clear();
                voltagesByCycle.clear();
                currentRawByCycle.clear();
                currentFilteredByCycle.clear();
                send(command);
            } catch (NumberFormatException e) {
                Toast.makeText(getActivity(), "Invalid number format", Toast.LENGTH_SHORT).show();
            }
        });

        return view;
    }

    private void setupChart() {
        lineChart.setInteractive(true);
        lineChart.setZoomEnabled(true);
        lineChart.setScrollEnabled(true);
        lineChart.setViewportCalculationEnabled(false);
        Axis xAxis = new Axis()
                .setHasLines(true)
                .setTextSize(12)
                .setName("Potential (mV)")
                .setTextColor(android.graphics.Color.parseColor("#212121"))
                .setMaxLabelChars(6);
        Axis yAxis = new Axis()
                .setHasLines(true)
                .setTextSize(12)
                .setName("Current (µA) (10³)")
                .setTextColor(android.graphics.Color.parseColor("#212121"))
                .setMaxLabelChars(6);
        LineChartData data = new LineChartData();
        data.setAxisXBottom(xAxis);
        data.setAxisYLeft(yAxis);
        lineChart.setLineChartData(data);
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
                entriesByCycle.clear();
                voltagesByCycle.clear();
                currentRawByCycle.clear();
                currentFilteredByCycle.clear();
                bufferSerial.clear();
                dataBuffer.setLength(0);
                progressBar.setProgress(0);
                progressBar.setVisibility(View.GONE);
                progressText.setText("0%");
                progressText.setVisibility(View.GONE);
                LineChartData data = new LineChartData();
                data.setAxisXBottom(new Axis().setHasLines(true).setTextSize(12).setName("Potential (mV)")
                        .setTextColor(android.graphics.Color.parseColor("#212121")).setMaxLabelChars(6));
                data.setAxisYLeft(new Axis().setHasLines(true).setTextSize(12).setName("Current (µA) (10³)")
                        .setTextColor(android.graphics.Color.parseColor("#212121")).setMaxLabelChars(6));
                lineChart.setLineChartData(data);
                Viewport viewport = new Viewport(-300f, 0.6f, 700f, -0.6f);
                lineChart.setMaximumViewport(viewport);
                lineChart.setCurrentViewport(viewport);
                lineChart.setZoomLevel(0, 0, 1f);
                Log.d(TAG, "Cleared all buffers, dataBuffer, and progressBar");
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

        if (voltagesByCycle.isEmpty() || currentFilteredByCycle.isEmpty()) {
            mainLooper.post(() -> Toast.makeText(getActivity(), "No data to export", Toast.LENGTH_SHORT).show());
            Log.d(TAG, "Export CSV failed: voltages or currents is empty");
            return;
        }

        try {
            String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String fileName = "VoltageVsCurrent_" + timestamp + ".csv";
            File directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File file = new File(directory, fileName);

            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write(("Start Voltage," + startVoltage + ",[mV]\n").getBytes());
                fos.write(("End Voltage," + endVoltage + ",[mV]\n").getBytes());
                fos.write(("Step," + stepVoltage + ",[mV]\n").getBytes());
                fos.write(("Repeat Times," + repeatTimes + ",[times]\n").getBytes());
                StringBuilder header = new StringBuilder("Voltage (mV)");
                for (int i = 0; i < repeatTimes; i++) {
                    header.append(",Current Cycle ").append(i + 1).append(" (uA)");
                }
                header.append("\n");
                fos.write(header.toString().getBytes());

                int maxPoints = 0;
                for (List<Double> cycleVoltages : voltagesByCycle) {
                    maxPoints = Math.max(maxPoints, cycleVoltages.size());
                }

                for (int i = 0; i < maxPoints; i++) {
                    StringBuilder line = new StringBuilder();
                    // Voltage (use first cycle's voltages, assuming all cycles have same voltages)
                    double voltage = voltagesByCycle.get(0).size() > i ? voltagesByCycle.get(0).get(i) : 0.0;
                    line.append(String.format(Locale.US, "%.2f", voltage));
                    // Currents for each cycle
                    for (int cycle = 0; cycle < repeatTimes; cycle++) {
                        double current = currentFilteredByCycle.get(cycle).size() > i ? currentFilteredByCycle.get(cycle).get(i) : 0.0;
                        line.append(String.format(Locale.US, ",%.2f", current));
                    }
                    line.append("\n");
                    fos.write(line.toString().getBytes());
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
        if (isUiAvailable()) {
            mainLooper.post(() -> {
                progressBar.setVisibility(View.GONE);
                progressText.setVisibility(View.GONE);
            });
        }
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
            byte[] buffer = new byte[2048];
            int len = usbSerialPort.read(buffer, READ_WAIT_MILLIS);
            Log.d(TAG, "Read " + len + " bytes");
            if (len > 0) {
                receive(buffer, len);
            }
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
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
    }

    private void receive(byte[] data, int len) {
        if (data.length == 0 || len == 0 || !isUiAvailable()) return;
        String receivedText = new String(data, 0, len).replaceAll("[^\\x20-\\x7E\\n;]", "");
        Log.d(TAG, "Received raw data: " + receivedText);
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
            Log.d(TAG, "Received line " + (receiverCount + 1) + "/" + expectedSamples + ": " + line);
            if (line.equals("a")) {
                Log.d(TAG, "Received echo: " + line);
                if (sendFuture != null) {
                    sendFuture.thenRun(() -> {
                        if (receiverCount >= expectedSamples) {
                            processCvData();
                        }
                    });
                    sendFuture = null;
                }
                continue;
            }
            if (!line.matches("-?\\d+\\s*;-?[0-9]*\\.?[0-9]*")) {
                Log.d(TAG, "Invalid data format: " + line);
                continue;
            }
            if (isReceiving) {
                bufferSerial.add(line);
                receiverCount++;
                int progress = (int) ((receiverCount / (float) expectedSamples) * 100);
                mainLooper.post(() -> {
                    progressBar.setProgress(progress);
                    progressText.setText(progress + "%");
                });
                if (receiverCount >= expectedSamples) {
                    isReceiving = false;
                    mainLooper.post(() -> {
                        progressBar.setVisibility(View.GONE);
                        progressText.setVisibility(View.GONE);
                    });
                    processCvData();
                }
            }
        }
    }

    private void processCvData() {
        List<String> buff = new ArrayList<>(bufferSerial);
        Log.d(TAG, "Processing " + buff.size() + " data points, expected: " + expectedSamples);

        int S_Vol = startVoltage;
        int E_Vol = endVoltage;
        int Step = stepVoltage;
        int RepeatTimes = repeatTimes;

        if (numStep % 2 != 0) {
            Log.w(TAG, "Adjusting numStep to be even: " + numStep);
            numStep += 1;
        }

        if (buff.size() >= 5) {
            for (int i = 0; i < 4; i++) {
                buff.set(i, buff.get(4));
                Log.d(TAG, "Replaced index " + i + " with " + buff.get(4));
            }
        }

        entriesByCycle.clear();
        voltagesByCycle.clear();
        currentRawByCycle.clear();
        currentFilteredByCycle.clear();

        // Initialize lists for each cycle
        for (int i = 0; i < RepeatTimes; i++) {
            entriesByCycle.add(new ArrayList<>());
            voltagesByCycle.add(new ArrayList<>());
            currentRawByCycle.add(new ArrayList<>());
            currentFilteredByCycle.add(new ArrayList<>());
        }

        // Process data into cycles
        int pointsPerCycle = numStep;
        for (int cycle = 0; cycle < RepeatTimes; cycle++) {
            List<Double> bufferVoltage = new ArrayList<>();
            List<Double> bufferCurrentRaw = new ArrayList<>();
            int startIndex = cycle * pointsPerCycle;
            int endIndex = Math.min(startIndex + pointsPerCycle, buff.size());

            for (int k = startIndex; k < endIndex; k++) {
                String l = buff.get(k);
                String[] parts = l.split(";");
                if (parts.length != 2) {
                    Log.w(TAG, "Invalid data parts: " + l);
                    continue;
                }
                String currentStr = parts[1].toLowerCase();
                if (currentStr.equals("inf") || currentStr.equals("-inf")) {
                    currentStr = bufferCurrentRaw.isEmpty() ? "0" : String.valueOf(bufferCurrentRaw.get(bufferCurrentRaw.size() - 1) / -25000);
                    Log.w(TAG, "Replaced inf value with: " + currentStr);
                }
                try {
                    double current = Double.parseDouble(currentStr) * -25000;
                    bufferCurrentRaw.add(current);

                    double voltage;
                    if (bufferVoltage.isEmpty()) {
                        voltage = S_Vol;
                    } else if (k % pointsPerCycle == 0) {
                        voltage = S_Vol;
                    } else if (((k / (pointsPerCycle / 2)) % 2) == 0) {
                        voltage = bufferVoltage.get(bufferVoltage.size() - 1) + Step;
                    } else if (k % (pointsPerCycle / 2) == 0) {
                        voltage = bufferVoltage.get(bufferVoltage.size() - 1);
                    } else {
                        voltage = bufferVoltage.get(bufferVoltage.size() - 1) - Step;
                    }
                    bufferVoltage.add(voltage);
                } catch (NumberFormatException e) {
                    Log.d(TAG, "Data parse error: " + l + ", error: " + e.getMessage());
                }
            }

            // Apply smoothing filter
            List<Double> bufferCurrentFiltered = new ArrayList<>();
            if (bufferCurrentRaw.size() > 0) {
                bufferCurrentFiltered.add(bufferCurrentRaw.get(0));
                if (bufferCurrentRaw.size() > 1) {
                    double avg = (bufferCurrentRaw.get(0) + bufferCurrentRaw.get(1)) / 2;
                    bufferCurrentFiltered.add(Math.round(avg * 1000.0) / 1000.0);
                }
                for (int i = 2; i < bufferCurrentRaw.size(); i++) {
                    double avg = (bufferCurrentRaw.get(i) + bufferCurrentRaw.get(i - 1) + bufferCurrentRaw.get(i - 2)) / 3;
                    bufferCurrentFiltered.add(Math.round(avg * 1000.0) / 1000.0);
                }
                while (bufferCurrentFiltered.size() < bufferCurrentRaw.size()) {
                    bufferCurrentFiltered.add(bufferCurrentRaw.get(bufferCurrentRaw.size() - 1));
                    Log.d(TAG, "Padded filtered current with last raw value");
                }
            }

            // Store data for this cycle
            for (int i = 0; i < bufferVoltage.size(); i++) {
                float v = bufferVoltage.get(i).floatValue();
                float c = bufferCurrentFiltered.get(i).floatValue() / 1000; // Scale to µA (10³)
                entriesByCycle.get(cycle).add(new PointValue(v, c));
            }
            voltagesByCycle.get(cycle).addAll(bufferVoltage);
            currentRawByCycle.get(cycle).addAll(bufferCurrentRaw);
            currentFilteredByCycle.get(cycle).addAll(bufferCurrentFiltered);

            Log.d(TAG, "Processed cycle " + (cycle + 1) + ": " + bufferVoltage.size() + " points");
        }

        Log.d(TAG, "Processed " + buff.size() + " total points, expected: " + expectedSamples);
        for (int cycle = 0; cycle < RepeatTimes; cycle++) {
            for (int i = Math.max(0, voltagesByCycle.get(cycle).size() - 5); i < voltagesByCycle.get(cycle).size(); i++) {
                Log.d(TAG, "Cycle " + (cycle + 1) + " point " + i + ": Voltage=" + voltagesByCycle.get(cycle).get(i) +
                        ", Current=" + currentFilteredByCycle.get(cycle).get(i));
            }
        }
        updateChart();
    }

    private void updateChart() {
        if (!isUiAvailable()) return;

        long currentTime = System.currentTimeMillis();
        if (currentTime - lastChartUpdate < CHART_UPDATE_INTERVAL) return;
        lastChartUpdate = currentTime;

        mainLooper.post(() -> {
            try {
                List<List<PointValue>> entriesCopy = new ArrayList<>();
                for (List<PointValue> cycle : entriesByCycle) {
                    entriesCopy.add(new ArrayList<>(cycle));
                }
                Log.d(TAG, "Plotting " + entriesCopy.size() + " cycles, total points: " +
                        entriesCopy.stream().mapToInt(List::size).sum());

                if (entriesCopy.isEmpty()) {
                    Log.d(TAG, "No data to plot, resetting chart to default range");
                    LineChartData data = new LineChartData();
                    data.setAxisXBottom(new Axis()
                            .setHasLines(true)
                            .setTextSize(12)
                            .setName("Potential (mV)")
                            .setTextColor(android.graphics.Color.parseColor("#212121"))
                            .setMaxLabelChars(6));
                    data.setAxisYLeft(new Axis()
                            .setHasLines(true)
                            .setTextSize(12)
                            .setName("Current (µA)")
                            .setTextColor(android.graphics.Color.parseColor("#212121"))
                            .setMaxLabelChars(6));
                    lineChart.setLineChartData(data);
                    Viewport viewport = new Viewport(startVoltage - 100f, 0.6f, endVoltage + 100f, -0.6f);
                    lineChart.setMaximumViewport(viewport);
                    lineChart.setCurrentViewport(viewport);
                    lineChart.setZoomLevel(0, 0, 1f);
                    return;
                }

                List<Line> lines = new ArrayList<>();
                float minCurrent = Float.MAX_VALUE, maxCurrent = Float.MIN_VALUE;
                float minVoltage = Float.MAX_VALUE, maxVoltage = Float.MIN_VALUE;

                // Create a Line for each cycle
                for (int cycle = 0; cycle < entriesCopy.size(); cycle++) {
                    List<PointValue> cycleEntries = entriesCopy.get(cycle);
                    if (cycleEntries.isEmpty()) continue;
                    int color = colors[cycle % colors.length]; // Cycle through colors
                    Line line = new Line(cycleEntries)
                            .setColor(color)
                            .setCubic(false)
                            .setHasPoints(false)
                            .setHasLines(true)
                            .setStrokeWidth(2);
                    lines.add(line);

                    // Calculate min/max for viewport
                    for (PointValue entry : cycleEntries) {
                        minCurrent = Math.min(minCurrent, entry.getY());
                        maxCurrent = Math.max(maxCurrent, entry.getY());
                        minVoltage = Math.min(minVoltage, entry.getX());
                        maxVoltage = Math.max(maxVoltage, entry.getX());
                    }
                }

                LineChartData data = new LineChartData(lines);

                float currentRange = maxCurrent - minCurrent;
                float currentPadding = Math.max(currentRange * 0.3f, 0.5f);
                if (currentRange == 0) {
                    minCurrent = -1.0f;
                    maxCurrent = 1.0f;
                }
                if (Math.abs(maxCurrent - minCurrent) < 0.2f) {
                    float midCurrent = (minCurrent + maxCurrent) / 2;
                    minCurrent = midCurrent - 0.1f;
                    maxCurrent = midCurrent + 0.1f;
                }
                minCurrent -= currentPadding;
                maxCurrent += currentPadding;
                if (minCurrent > maxCurrent) {
                    float temp = minCurrent;
                    minCurrent = maxCurrent;
                    maxCurrent = temp;
                }

                minVoltage = Math.min(minVoltage, (float) startVoltage - 200);
                maxVoltage = Math.max(maxVoltage, (float) endVoltage + 200);
                float voltageRange = maxVoltage - minVoltage;
                float voltagePadding = Math.max(voltageRange * 0.01f, 100f);
                minVoltage -= voltagePadding;
                maxVoltage += voltagePadding;
                if (minVoltage > maxVoltage) {
                    float temp = minVoltage;
                    minVoltage = maxVoltage;
                    maxVoltage = temp;
                }

                List<AxisValue> xValues = new ArrayList<>();
                float step = (maxVoltage - minVoltage) / 10;
                for (float v = minVoltage; v <= maxVoltage; v += step) {
                    xValues.add(new AxisValue(v).setLabel(String.format(Locale.US, "%.0f", v)));
                }
                Axis xAxis = new Axis(xValues)
                        .setHasLines(true)
                        .setTextSize(12)
                        .setName("Potential (mV)")
                        .setTextColor(android.graphics.Color.parseColor("#212121"))
                        .setMaxLabelChars(6);
                Axis yAxis = new Axis()
                        .setHasLines(true)
                        .setTextSize(12)
                        .setName("Current (µA) (10³)")
                        .setTextColor(android.graphics.Color.parseColor("#212121"))
                        .setMaxLabelChars(6);
                data.setAxisXBottom(xAxis);
                data.setAxisYLeft(yAxis);

                float labelMargin = 10f;
                Viewport viewport = new Viewport(
                        minVoltage - labelMargin,
                        maxCurrent + labelMargin,
                        maxVoltage + labelMargin,
                        minCurrent - labelMargin
                );
                lineChart.setMaximumViewport(viewport);
                lineChart.setCurrentViewport(viewport);

                lineChart.setZoomLevel(
                        (minVoltage + maxVoltage) / 2,
                        (minCurrent + maxCurrent) / 2,
                        1f
                );

                lineChart.setLineChartData(data);

                Log.d(TAG, "Viewport: x=[" + (minVoltage - labelMargin) + ", " + (maxVoltage + labelMargin) +
                        "] mV, y=[" + (minCurrent - labelMargin) + ", " + (maxCurrent + labelMargin) + "] (scaled)");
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
        return lineChart != null && progressBar != null && progressText != null && lineChart.isShown() && getActivity() != null && !isDetached() && isAdded();
    }

    private void onRunError(Exception e) {
        Log.d(TAG, "Connection lost: " + e.getMessage());
        disconnect();
    }
}