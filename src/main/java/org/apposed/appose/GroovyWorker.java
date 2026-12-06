/*-
 * #%L
 * Appose: multi-language interprocess cooperation with shared memory.
 * %%
 * Copyright (C) 2023 - 2026 Appose developers.
 * %%
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 * 
 * 1. Redistributions of source code must retain the above copyright notice,
 *    this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 * #L%
 */

package org.apposed.appose;

import groovy.lang.Binding;
import groovy.lang.GroovyShell;
import org.apposed.appose.Service.RequestType;
import org.apposed.appose.Service.ResponseType;
import org.apposed.appose.util.Json;
import org.apposed.appose.util.Messages;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;

/**
 * The Appose worker for running Groovy scripts.
 * <p>
 * Like all Appose workers, this program conforms to the Appose worker process
 * contract, meaning it accepts requests on stdin and produces responses on
 * stdout, both formatted according to Appose's assumptions.
 * </p>
 * <p>
 * For details, see the
 * <a href="https://github.com/apposed/appose/blob/-/README.md#workers">Appose
 * README</a>.
 * </p>
 */
public class GroovyWorker {

	private static final Map<String, Object> initVars = new ConcurrentHashMap<>();
	private final Map<String, Task> tasks = new ConcurrentHashMap<>();
	private final Deque<Task> queue = new ArrayDeque<>();
	private final Map<String, Object> exports = new ConcurrentHashMap<>();
	private final Map<String, PendingCall> calls = new ConcurrentHashMap<>();
	private volatile boolean running = true;

	/** Managed shared memory, as used over the connection to the service, if any. */
	private final MemoryLink memoryLink;

	public GroovyWorker() {
		// Flag that we're in worker mode for auto-proxy serialization.
		Messages.workerMode = true;
		Messages.workerExports = exports;
		Messages.workerInstance = this;

		// Send objects (e.g. images) via managed shared memory only if the
		// service provides a backend this worker knows; otherwise, they are
		// sent as proxies.
		MemoryBackends.useFromEnvironment();
		MemoryBackend memory = MemoryBackends.backend();
		memoryLink = memory == null ? null : memory.link(new Peer() {
			@Override
			public void send(Map<String, Object> message) {
				GroovyWorker.this.send(message);
			}

			@Override
			public Object call(String function, List<Object> args) {
				return invoke(function, "call", null, args);
			}
		});

		new Thread(this::processInput, "Appose-Receiver").start();
		new Thread(this::cleanupThreads, "Appose-Janitor").start();
	}

	/** Processes tasks from the task queue. */
	public void run() {
		while (running) {
			if (queue.isEmpty()) {
				// Nothing queued, so wait a bit.
				try {
					Thread.sleep(50);
				}
				catch (InterruptedException exc) {
					// Treat interruption as a request to shut down.
					running = false;
					break;
				}
				continue;
			}
			Task task = queue.pop();
			task.run();
		}
	}

	/**
	 * Performs an operation on an object living in the service process,
	 * blocking until the service replies with the outcome.
	 *
	 * @param var The name of the exported service object.
	 * @param op The operation: "get" (property), "call", or "dir".
	 * @param name The property name, for "get" operations.
	 * @param args The arguments, for "call" operations.
	 * @return The result of the operation.
	 * @throws RuntimeException If the operation fails in the service process.
	 */
	public Object invoke(String var, String op, String name, List<Object> args) {
		String callID = UUID.randomUUID().toString();
		PendingCall pending = new PendingCall();
		calls.put(callID, pending);
		Map<String, Object> request = new HashMap<>();
		request.put("responseType", ResponseType.CALL.toString());
		request.put("call", callID);
		request.put("var", var);
		request.put("op", op);
		if (name != null) request.put("name", name);
		if (args != null) request.put("args", args);
		try {
			if (!running) throw new IllegalStateException("Service connection closed");
			send(request);
			pending.latch.await();
		}
		catch (InterruptedException exc) {
			calls.remove(callID);
			throw new RuntimeException(exc);
		}
		catch (RuntimeException exc) {
			calls.remove(callID);
			throw exc;
		}
		Map<String, Object> reply = pending.reply;
		Object error = reply.get("error");
		if (error != null) throw new RuntimeException(error.toString());
		return reply.get("result");
	}

	/** Sends a message to the service. */
	private void send(Map<String, Object> response) {
		// NB: Hold the views of managed regions the message refers to until
		// it is written, so that no release of them overtakes the message.
		List<SharedMemoryView> managed = new ArrayList<>();
		String encoded = Messages.encode(response, null, memoryLink, managed);
		print(encoded);
		// NB: Using the list here keeps its views reachable until now.
		managed.clear();
	}

	/** Writes an encoded message to the service. */
	private static void print(String encoded) {
		// NB: Messages may be sent from multiple threads, and must not interleave.
		synchronized (System.out) {
			System.out.println(encoded);
			// NB: Flush is necessary to ensure service receives the data!
			System.out.flush();
		}
	}

	private void processInput() {
		BufferedReader stdin = new BufferedReader(new InputStreamReader(System.in));
		while (true) {
			String line;
			try {
				line = stdin.readLine();
			}
			catch (IOException exc) {
				line = null;
			}
			if (line == null) {
				running = false;
				// Release any threads still awaiting replies from the service.
				for (String callID : calls.keySet()) {
					PendingCall pending = calls.remove(callID);
					if (pending != null) {
						pending.resolve(Collections.singletonMap("error", "Service connection closed"));
					}
				}
				if (memoryLink != null) memoryLink.close();
				break;
			}

			// NB: Handle each request in its own method, so that no reference
			// to it lingers here while awaiting the next one.
			receive(line);
		}
	}

	/**
	 * Decodes and handles a request from the service. Whatever goes wrong,
	 * this must not stop the receiver; and whoever awaits the outcome of the
	 * request must be told.
	 */
	private void receive(String line) {
		Map<String, Object> request;
		try {
			request = Messages.decode(line, memoryLink);
		}
		catch (RuntimeException exc) {
			reject(line, Messages.stackTrace(exc));
			return;
		}
		try {
			handleRequest(request);
		}
		catch (RuntimeException exc) {
			String error = Messages.stackTrace(exc);
			System.err.println("Invalid request: " + line + "\n" + error);
			// NB: If the request was meant to start a task, the service is
			// waiting for that task to finish, so we must report it failed.
			Object uuid = request.get("task");
			if (uuid instanceof String && !tasks.containsKey(uuid)) {
				new Task((String) uuid, null, null).fail(error);
			}
		}
	}

	/**
	 * Reports a request from the service that could not be decoded:
	 * fails its task, or the call awaiting it, if any.
	 */
	private void reject(String line, String error) {
		Object raw;
		try {
			raw = Json.parseJson(line);
		}
		catch (RuntimeException exc) {
			raw = null;
		}
		Map<?, ?> map = raw instanceof Map ? (Map<?, ?>) raw : Collections.emptyMap();
		Object requestType = map.get("requestType");
		Object uuid = map.get("task");
		if (RequestType.EXECUTE.toString().equals(requestType) && uuid != null) {
			Map<String, Object> response = new HashMap<>();
			response.put("task", uuid.toString());
			response.put("responseType", ResponseType.FAILURE.toString());
			response.put("error", "Worker could not decode the task request:\n" + error);
			send(response);
			return;
		}
		if (RequestType.REPLY.toString().equals(requestType)) {
			Object callID = map.get("call");
			PendingCall pending = callID == null ? null : calls.remove(callID.toString());
			if (pending != null) {
				pending.resolve(Collections.singletonMap("error",
					"Worker could not decode the service's reply:\n" + error));
				return;
			}
		}
		System.err.println("Invalid request, which could not be decoded: " + line + "\n" + error);
	}

	private void handleRequest(Map<String, Object> request) {
		String uuid = (String) request.get("task");
		String requestType = (String) request.get("requestType");

		switch (RequestType.valueOf(requestType)) {
			case EXECUTE:
				String script = (String) request.get("script");
				@SuppressWarnings({"rawtypes", "unchecked"})
				Map<String, Object> inputs = (Map) request.get("inputs");
				String queue = (String) request.get("queue");
				Task task = new Task(uuid, script, inputs);
				tasks.put(uuid, task);
				if ("main".equals(queue)) {
					// Add the task to the main thread queue.
					this.queue.add(task);
				}
				else {
					// Create a thread and save a reference to it,
					// in case its script somehow kills the thread.
					//
					// Assign task.thread only AFTER start() returns. Otherwise the
					// janitor (cleanupThreads) can observe task.thread set while
					// the thread is not yet alive (the window between Thread()
					// construction and start()) and spuriously fail the task with
					// "thread death". See apposed/appose#15.
					Thread t = new Thread(task::run, "Appose-" + uuid);
					t.start();
					task.thread = t;
				}
				break;

			case REPLY:
				Object callID = request.get("call");
				PendingCall pending = callID == null ? null : calls.remove(callID.toString());
				if (pending == null) {
					System.err.println("No such call: " + callID);
					return;
				}
				pending.resolve(request);
				break;

			case CANCEL:
				Task taskToCancel = tasks.get(uuid);
				if (taskToCancel == null) {
					System.err.println("No such task: " + uuid);
					return;
				}
				taskToCancel.cancelRequested = true;
				break;
		}
	}

	private void cleanupThreads() {
		while (running) {
			try {
				Thread.sleep(50);
			}
			catch (InterruptedException exc) {
				running = false;
				break;
			}
			Map<String, Task> dead = tasks.entrySet().stream()
					.filter(Objects::nonNull)
					.filter(entry -> isTaskDead(entry.getValue()))
					.collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
			for (Map.Entry<String, Task> entry : dead.entrySet()) {
				String uuid = entry.getKey();
				Task task = entry.getValue();
				tasks.remove(uuid);
				if (!task.finished) {
					// The task died before reporting a terminal status.
					// We report this situation as failure by thread death.
					task.fail("thread death");
				}
			}
		}
	}

	private boolean isTaskDead(Task task) {
		return task.thread != null && !task.thread.isAlive();
	}

	public static void main(String... args) {
		// Identify this worker to the service, which checks compatibility.
		// NB: This must happen first, before any slow startup scripts.
		Map<String, Object> hello = new HashMap<>();
		hello.put("responseType", ResponseType.HELLO.toString());
		hello.put("implementation", "appose-java");
		hello.put("version", Appose.version());
		print(Messages.encode(hello));

		// Register libraries, then execute init script, if provided via
		// environment variables. This happens before the worker's I/O loop
		// starts, which is useful for initialization that must happen before
		// the worker begins processing tasks.
		// NB: Libraries are registered by a separate script, since the init
		// script may use them, and Groovy resolves classes at compile time.
		runStartupScript("APPOSE_LIBRARY_SCRIPT", "Library", false);
		runStartupScript("APPOSE_INIT_SCRIPT", "Init", true);

		new GroovyWorker().run();
	}

	private static void runStartupScript(String envVar, String label, boolean export) {
		String scriptPath = System.getenv(envVar);
		if (scriptPath == null) return;
		File scriptFile = new File(scriptPath);
		if (!scriptFile.exists()) return;
		try {
			String code = new String(Files.readAllBytes(scriptFile.toPath()), StandardCharsets.UTF_8);
			Binding binding = new Binding();
			GroovyShell shell = new GroovyShell(GroovyLibraries.classLoader(), binding);
			shell.evaluate(code);
			// Store all variables from the script for use in tasks.
			if (export) initVars.putAll(binding.getVariables());
			// Clean up the temp file.
			scriptFile.delete();
		}
		catch (Exception e) {
			System.err.println("[WARNING] " + label + " script failed: " + e.getMessage());
		}
	}

	/**
	 * Task object tracking the execution of a script. Accessible from the Groovy
	 * script.
	 */
	public class Task {
		public final String uuid;
		public final Map<Object, Object> outputs = new ConcurrentHashMap<>();
		public boolean cancelRequested;

		private final String script;
		private Map<String, Object> inputs;
		private boolean finished;
		private Thread thread;

		public Task(String uuid, String script, Map<String, Object> inputs) {
			this.uuid = uuid;
			this.script = script;
			this.inputs = inputs;
		}

		@SuppressWarnings("unused")
		public void export(Map<String, Object> vars) {
			exports.putAll(vars);
		}

		@SuppressWarnings("unused")
		public void update(String message) {
			update(message, null, null, null);
		}

		@SuppressWarnings("unused")
		public void update(Long current, Long maximum) {
			update(null, current, maximum, null);
		}

		@SuppressWarnings("unused")
		public void update(Map<String, Object> info) {
			update(null, null, null, info);
		}

		@SuppressWarnings("unused")
		public void update(String message, Long current, Long maximum) {
			update(message, current, maximum, null);
		}

		@SuppressWarnings("unused")
		public void update(String message, Long current, Long maximum, Map<String, Object> info) {
			Map<String, Object> args = new HashMap<>();
			if (message != null) args.put("message", message);
			if (current != null) args.put("current", current);
			if (maximum != null) args.put("maximum", maximum);
			if (info != null) args.put("info", info);
			respond(ResponseType.UPDATE, args);
		}

		@SuppressWarnings("unused")
		public void cancel() {
			respond(ResponseType.CANCELATION, null);
		}

		@SuppressWarnings("unused")
		public void fail() {
			fail(null);
		}

		public void fail(String error) {
			Map<String, Object> args = error == null ? null : //
				Collections.singletonMap("error", error);
			respond(ResponseType.FAILURE, args);
		}

		private void run() {
			try {
				// Populate script bindings.
				Binding binding = new Binding();
				binding.setVariable("task", Task.this);
				initVars.forEach(binding::setVariable);
				exports.forEach(binding::setVariable);
				inputs.forEach(binding::setVariable);

				// Inform the calling process that the script is launching.
				reportLaunch();

				// Execute the script.
				Object result;

				GroovyShell shell = new GroovyShell(GroovyLibraries.classLoader(), binding);
				result = shell.evaluate(script);

				// Report the results to the Appose calling process.
				if (result instanceof Map) {
					// Script produced a map; add all entries to the outputs.
					outputs.putAll((Map<?, ?>) result);
				}
				else if (result != null) {
					// Script produced a non-map; add it alone to the outputs.
					outputs.put("result", result);
				}
				reportCompletion();
			}
			catch (Exception exc) {
				fail(Messages.stackTrace(exc));
			}
			finally {
				// NB: Drop the inputs and outputs, so that shared memory regions
				// among them are released as soon as the script no longer uses them.
				inputs = null;
				outputs.clear();
			}
		}

		private void reportLaunch() {
			respond(ResponseType.LAUNCH, null);
		}

		private void reportCompletion() {
			Map<String, Object> args = Collections.singletonMap("outputs", outputs);
			respond(ResponseType.COMPLETION, args);
		}

		private void respond(ResponseType responseType, Map<String, Object> args) {
			boolean alreadyTerminated = false;
			if (responseType.isTerminal()) {
				if (finished) {
					// This is not the first terminal response. Let's
					// remember, in case an exception is generated below,
					// so that we can avoid infinite recursion loops.
					alreadyTerminated = true;
				}
				finished = true;
			}

			Map<String, Object> response = args == null ? new HashMap<>() : new HashMap<>(args);
			response.put("task", uuid);
			response.put("responseType", responseType.toString());
			try {
				send(response);
			}
			catch (Exception exc) {
				if (alreadyTerminated) {
					// An exception triggered a failure response which
					// then triggered another exception. Let's stop here
					// to avoid the risk of infinite recursion loops.
					return;
				}
				// Encoding can fail due to unsupported types, when the
				// response or its elements are not supported by JSON encoding.
				// No matter what goes wrong, we want to tell the caller.
				fail(Messages.stackTrace(exc));
			}
		}
	}

	/** A call from this worker into a service object, awaiting the service's reply. */
	private static class PendingCall {
		final CountDownLatch latch = new CountDownLatch(1);
		volatile Map<String, Object> reply;

		void resolve(Map<String, Object> reply) {
			this.reply = reply;
			latch.countDown();
		}
	}
}
