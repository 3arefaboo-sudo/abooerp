package com.example.ui.shipments

import com.example.data.ApiResponse
import com.example.network.ApiService
import java.lang.reflect.Proxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShipmentsViewModelTest {
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun initDoesNotThrowAndLoadsShipments() = runTest(testDispatcher) {
        val fakeApi = Proxy.newProxyInstance(
            ApiService::class.java.classLoader,
            arrayOf(ApiService::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getShipments" -> ApiResponse(success = true, data = emptyList<Any>())
                else -> throw AssertionError("Unexpected API call: ${method.name}")
            }
        } as ApiService

        val viewModel = ShipmentsViewModel(fakeApi)

        assertTrue(viewModel.search.value is ShipmentsViewModel.SearchState.Idle)
        advanceUntilIdle()
        val state = viewModel.uiState.value
        assertTrue(state is ShipmentsState.Success)
        assertEquals(emptyList<Any>(), (state as ShipmentsState.Success).shipments)
    }
}
