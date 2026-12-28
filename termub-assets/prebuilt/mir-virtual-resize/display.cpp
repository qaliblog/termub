/*
 * Copyright © Canonical Ltd.
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the GNU Lesser General Public License version 2 or 3,
 * as published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

#include "display.h"
#include "display_configuration.h"
#include <mir/graphics/display_configuration.h>
#include <mir/graphics/event_handler_register.h>
#include <mir/log.h>

#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <sys/inotify.h>
#include <unistd.h>
#include <utility>

namespace mg = mir::graphics;
namespace mgv = mir::graphics::virt;

namespace
{
auto build_configuration(std::vector<mgv::VirtualOutputConfig> const& output_sizes)
-> std::unique_ptr<mgv::DisplayConfiguration>
{
    std::vector<mg::DisplayConfigurationOutput> output_configurations;
    for (auto const& output: output_sizes)
    {
        output_configurations.push_back(mgv::DisplayConfiguration::build_output(output));
    }
    return std::make_unique<mgv::DisplayConfiguration>(output_configurations);
}
}

mgv::Display::Display(std::vector<VirtualOutputConfig> const& output_sizes)
    : display_configuration{build_configuration(output_sizes)}
{
}

mgv::Display::~Display()
{
    if (control_watch_fd >= 0)
        ::close(control_watch_fd);
}

void mgv::Display::for_each_display_sync_group(std::function<void(DisplaySyncGroup &)> const&)
{
}

std::unique_ptr<mg::DisplayConfiguration> mgv::Display::configuration() const
{
    std::lock_guard lock{mutex};
    return display_configuration->clone();
}

bool mgv::Display::apply_if_configuration_preserves_display_buffers(mir::graphics::DisplayConfiguration const& conf)
{
    configure(conf);
    return true;
}

void mgv::Display::configure(mir::graphics::DisplayConfiguration const& conf)
{
    auto const* new_conf = dynamic_cast<DisplayConfiguration const*>(&conf);
    if (!new_conf)
        return;

    std::lock_guard lock{mutex};
    display_configuration = std::make_shared<DisplayConfiguration>(*new_conf);
}

void mgv::Display::register_configuration_change_handler(
    mir::graphics::EventHandlerRegister& handlers,
    mir::graphics::DisplayConfigurationChangeHandler const& conf_change_handler)
{
    {
        std::lock_guard lock{mutex};
        configuration_change_handler = conf_change_handler;
    }

    char const* configured_dir = std::getenv("TERMUB_DISPLAY_CONTROL_DIR");
    if (!configured_dir || !*configured_dir)
        configured_dir = "/run/termub";
    std::string const request_path = std::string{configured_dir} + "/display-resize";

    int fd = ::inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    if (fd < 0)
    {
        mir::log_warning("virtual: cannot create resize control watch: %s", std::strerror(errno));
        return;
    }
    if (::inotify_add_watch(fd, configured_dir, IN_CLOSE_WRITE | IN_MOVED_TO) < 0)
    {
        mir::log_warning("virtual: cannot watch resize control directory %s: %s",
            configured_dir, std::strerror(errno));
        ::close(fd);
        return;
    }
    ::unlink(request_path.c_str());

    {
        std::lock_guard lock{mutex};
        control_watch_fd = fd;
        control_request_path = request_path;
    }
    handlers.register_fd_handler({fd}, this, [this](int ready_fd) { handle_control(ready_fd); });
    mir::log_info("virtual: live resize control watching %s", request_path.c_str());
}

void mgv::Display::handle_control(int fd)
{
    bool request_seen = false;
    for (;;)
    {
        char events[1024];
        ssize_t const length = ::read(fd, events, sizeof(events));
        if (length < 0)
        {
            if (errno == EINTR)
                continue;
            if (errno != EAGAIN && errno != EWOULDBLOCK)
                mir::log_warning("virtual: resize control watch failed: %s", std::strerror(errno));
            break;
        }
        if (length == 0)
            break;
        request_seen = true;
    }
    if (!request_seen)
        return;

    std::string path;
    {
        std::lock_guard lock{mutex};
        path = control_request_path;
    }
    int request_fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (request_fd < 0)
        return;
    char buffer[128];
    ssize_t const length = ::read(request_fd, buffer, sizeof(buffer) - 1);
    ::close(request_fd);
    if (length <= 0)
        return;
    buffer[length] = '\0';

    unsigned width = 0, height = 0;
    if (std::sscanf(buffer, "resize %ux%u", &width, &height) != 2)
    {
        mir::log_warning("virtual: ignoring malformed resize request: %s", buffer);
        return;
    }
    if (width == 0 || height == 0 || width > 4096 || height > 4096)
    {
        mir::log_warning("virtual: ignoring out-of-range resize %ux%u", width, height);
        return;
    }
    request_resize(mir::geometry::Size{static_cast<int>(width), static_cast<int>(height)});
}

void mgv::Display::request_resize(mir::geometry::Size size)
{
    mir::graphics::DisplayConfigurationChangeHandler handler;
    {
        std::lock_guard lock{mutex};
        bool unchanged = true;
        display_configuration->for_each_output([&](mir::graphics::DisplayConfigurationOutput const& output)
        {
            if (!output.modes.empty() && output.modes[output.current_mode_index].size == size)
                return;
            unchanged = false;
        });
        if (unchanged)
            return;

        auto updated = std::make_shared<DisplayConfiguration>(*display_configuration);
        updated->set_output_size(size);
        display_configuration = std::move(updated);
        handler = configuration_change_handler;
    }

    mir::log_info("virtual: live output resize to %dx%d", size.width.as_int(), size.height.as_int());
    if (handler)
        handler();
}

void mgv::Display::pause()
{
}

void mgv::Display::resume()
{
}

std::shared_ptr<mg::Cursor> mgv::Display::create_hardware_cursor()
{
    return nullptr;
}
