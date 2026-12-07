package com.modules.mainapp;

import com.modules.waitermodule.service.WaiterService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
public class WaiterControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private WaiterService waiterService;


}
