/* Minimal libudev declarations for compiling Mir's mir/udev/wrapper.h on a
 * guest without libudev-dev. The virtual display plugin never calls libudev. */
#ifndef TERMUB_MINIMAL_LIBUDEV_H
#define TERMUB_MINIMAL_LIBUDEV_H
#include <sys/types.h>
struct udev;
struct udev_device;
struct udev_list_entry;
struct udev_enumerate;
struct udev_monitor;
#endif
