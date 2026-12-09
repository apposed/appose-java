package org.apposed.appose.util;

import java.util.function.Consumer;

import org.apposed.appose.TaskEvent;

/**
 * Ready-made task event consumers.
 */
public class TaskListeners
{

	public static final Consumer< TaskEvent > STD = event -> {
		if ( event.message != null && !event.message.isEmpty() )
			System.out.println( event.responseType + " - " + event.message );
	};

	public static final Consumer< TaskEvent > VOID = event -> {};

	private TaskListeners()
	{}
}
