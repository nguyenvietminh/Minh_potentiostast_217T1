package com.hoho.android.usbserial.examples;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentTransaction;

import com.google.android.material.tabs.TabLayout;

public class ModeratorMeasurement extends Fragment {

    private static final String TAG = "MeasurementFragment";

    private int deviceId;
    private int portNum;
    private int baudRate;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setRetainInstance(true);
        // Lấy tham số từ Bundle
        if (getArguments() != null) {
            deviceId = getArguments().getInt("device");
            portNum = getArguments().getInt("port");
            baudRate = getArguments().getInt("baud");
        }
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.moderator_measurement, container, false);

        // Khởi tạo TabLayout
        TabLayout tabLayout = view.findViewById(R.id.tab_layout);
        tabLayout.addTab(tabLayout.newTab().setText("EIS"));
        tabLayout.addTab(tabLayout.newTab().setText("CA"));
        tabLayout.addTab(tabLayout.newTab().setText("SWV"));
        tabLayout.addTab(tabLayout.newTab().setText("CV"));
        tabLayout.addTab(tabLayout.newTab().setText("DPV"));// dpv

        // Hiển thị fragment mặc định (EIS)
        if (savedInstanceState == null) {
            switchToFragment("EIS");
        }

        // Xử lý sự kiện chọn tab
        tabLayout.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override
            public void onTabSelected(TabLayout.Tab tab) {
                switchToFragment(tab.getText().toString());
            }

            @Override
            public void onTabUnselected(TabLayout.Tab tab) {}

            @Override
            public void onTabReselected(TabLayout.Tab tab) {
                switchToFragment(tab.getText().toString());
            }
        });

        return view;
    }

    private void switchToFragment(String mode) {
        Fragment fragment;
        String tag;

        // Tạo Bundle để truyền tham số
        Bundle args = new Bundle();
        args.putInt("device", deviceId);
        args.putInt("port", portNum);
        args.putInt("baud", baudRate);
        args.putBoolean("withIoManager", false);

        // Chọn fragment dựa trên mode
        switch (mode) {
            case "EIS":
                fragment = new EIS3E();
                tag = "eis";
                break;
            case "CA":
                fragment = new CA();
                tag = "ca";
                break;
            case "SWV":
                fragment = new SWV();
                tag = "swv";
                break;
            case "CV":
                fragment = new CV();
                tag = "cv";
                break;
            case "DPV":
                fragment = new DPV();
                tag = "dpv";
                break;
            default:
                fragment = new EIS3E(); // Mặc định là EIS
                tag = "eis";
                break;
        }

        fragment.setArguments(args);

        // Thay thế fragment trong container
        FragmentManager fragmentManager = getChildFragmentManager();
        FragmentTransaction transaction = fragmentManager.beginTransaction();
        transaction.replace(R.id.fragment_container, fragment, tag);
        transaction.addToBackStack(null); // Thêm vào ngăn xếp để hỗ trợ quay lại
        transaction.commit();
    }
}